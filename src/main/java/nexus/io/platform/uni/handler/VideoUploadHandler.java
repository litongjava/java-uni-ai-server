package nexus.io.platform.uni.handler;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import nexus.io.model.upload.UploadFile;
import nexus.io.platform.uni.consts.UniConsts;
import nexus.io.platform.uni.services.R2VideoStore;
import nexus.io.tio.http.common.HttpMethod;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.server.handler.HttpRequestHandler;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.S3Exception;

public class VideoUploadHandler implements HttpRequestHandler {
  private static final String TOKEN = System.getenv().getOrDefault("VIDEO_UPLOAD_TOKEN", "123456");
  static final Path DIRECTORY = Path.of(UniConsts.DATA_DIR, "videos");

  private static final long MAX_SIZE = 1L << 30;
  private static final Path PARTS = Path.of(UniConsts.DATA_DIR, "r2-parts");
  private final R2VideoStore store = new R2VideoStore();

  @Override
  public HttpResponse handle(HttpRequest request) throws IOException {
    if (request.getMethod() != HttpMethod.POST) {
      return HttpResponse.json(request, Map.of("error", "POST required")).setStatus(405);
    }
    if (TOKEN.isBlank() || !TOKEN.equals(request.getHeader("token"))) {
      return HttpResponse.json(request, Map.of("error", "Invalid token")).setStatus(401);
    }
    boolean image = request.getRequestLine().getPath().endsWith("/image");
    String subject = field(request, "subject", image);
    String topic = field(request, "topic", image);
    String language = field(request, "language", image);
    String lesson = null;
    if (image || subject != null || topic != null || language != null) {
      if (subject == null || !subject.matches("math|physics|chemistry|cs")
          || topic == null || !topic.matches("[a-z0-9_]{1,128}") || language == null || !language.matches("en|zh")) {
        return HttpResponse.json(request, Map.of("error", "Invalid or incomplete lesson fields")).setStatus(400);
      }
      lesson = subject + "/" + topic + "/" + language;
      if (image) {
        String scene = field(request, "scene", true);
        if (scene != null && !scene.matches("0?[1-9]|[1-9][0-9]")) {
          return HttpResponse.json(request, Map.of("error", "Scene must be 1-99")).setStatus(400);
        }
        lesson += (scene == null ? "" : String.format(Locale.ROOT, "-%02d", Integer.parseInt(scene))) + ".jpg";
      } else {
        lesson += ".mp4";
      }
    }
    String size = request.getHeader("upload-size");
    if (!image && size != null) {
      try {
        return append(request, lesson, Long.parseLong(size), Long.parseLong(request.getHeader("upload-offset")));
      } catch (NumberFormatException e) {
        return HttpResponse.json(request, Map.of("error", "Invalid upload headers")).setStatus(400);
      }
    }
    Object[] files = request.getParams().get("file");
    if (files == null || files.length != 1 || !(files[0] instanceof UploadFile file)
        || file.getData() == null || file.getData().length == 0) {
      return HttpResponse.json(request, Map.of("error", "One non-empty file required")).setStatus(400);
    }
    byte[] data = file.getData();
    if (image) {
      if (data.length > 5 * 1024 * 1024) {
        return HttpResponse.json(request, Map.of("error", "Maximum JPEG size is 5 MiB")).setStatus(413);
      }
      if (!isJpeg(data)) {
        return HttpResponse.json(request, Map.of("error", "Valid JPEG required")).setStatus(415);
      }
      return publish(request, lesson, null, RequestBody.fromBytes(data), data.length);
    }
    if (file.getName() == null || !file.getName().toLowerCase(Locale.ROOT).endsWith(".mp4")
        || !isMp4(data)) {
      return HttpResponse.json(request, Map.of("error", "MP4 required")).setStatus(415);
    }
    if (data.length > MAX_SIZE) {
      return HttpResponse.json(request, Map.of("error", "Maximum size is 1 GiB")).setStatus(413);
    }
    return publish(request, lesson, UUID.randomUUID().toString(), RequestBody.fromBytes(data), data.length);
  }

  private HttpResponse publish(HttpRequest request, String lesson, String id, RequestBody body, int size) {
    String key = lesson == null ? "uploads/" + id + ".mp4" : lesson;
    try {
      String url = store.upload(key, body, size);
      String name = key.substring(key.lastIndexOf('/') + 1);
      return HttpResponse.json(request, Map.of("filename", name, "size", size, "url", url));
    } catch (S3Exception e) {
      if (e.statusCode() == 412 || e.statusCode() == 409) {
        return HttpResponse.json(request, Map.of("error", "File already exists")).setStatus(409);
      }
      return HttpResponse.json(request, Map.of("error", "R2 write rejected", "status", e.statusCode())).setStatus(502);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return HttpResponse.json(request, Map.of("error", "R2 upload interrupted")).setStatus(503);
    } catch (R2VideoStore.VerificationException e) {
      return HttpResponse.json(request, Map.of("error", e.getMessage(), "key", key)).setStatus(502);
    } catch (IOException | RuntimeException e) {
      return HttpResponse.json(request, Map.of("error", "R2 write could not be confirmed")).setStatus(502);
    }
  }

  private static String field(HttpRequest request, String name, boolean allowForm) {
    String value = request.getHeader("upload-" + name);
    return value == null && allowForm ? request.getParam(name) : value;
  }

  private static boolean isJpeg(byte[] data) {
    if (data.length < 4 || data[0] != -1 || data[1] != -40 || data[data.length - 2] != -1 || data[data.length - 1] != -39) {
      return false;
    }
    var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
    try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
      reader.setInput(input);
      return (long) reader.getWidth(0) * reader.getHeight(0) <= 4096L * 2160 && reader.read(0) != null;
    } catch (IOException | RuntimeException e) {
      return false;
    } finally {
      reader.dispose();
    }
  }

  private static boolean isMp4(byte[] data) {
    return data.length >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p';
  }

  // Serialize offset checks and writes so duplicate requests cannot append twice.
  private HttpResponse append(HttpRequest request, String lesson, long size, long offset) throws IOException {
    if (size > MAX_SIZE) {
      return HttpResponse.json(request, Map.of("error", "Maximum size is 1 GiB")).setStatus(413);
    }
    byte[] data = request.getBody();
    if (offset < 0 || offset >= size || data == null || data.length == 0 || data.length > size - offset) {
      return HttpResponse.json(request, Map.of("error", "Invalid chunk range")).setStatus(400);
    }
    String id = request.getHeader("upload-id");
    if (offset == 0) {
      if (!isMp4(data)) {
        return HttpResponse.json(request, Map.of("error", "MP4 required")).setStatus(415);
      }
      id = UUID.randomUUID().toString();
    } else if (id == null || !id.matches("[0-9a-f-]{36}")) {
      return HttpResponse.json(request, Map.of("error", "Invalid upload ID")).setStatus(400);
    }
    // Bind subsequent chunks to the same destination and total size.
    String target = lesson == null ? "uploads" : lesson.replace('/', '-');
    Path part = PARTS.resolve(id + "-" + size + "-" + target + ".part");
    synchronized (this) {
      if (offset == 0) {
        Files.createDirectories(PARTS);
        cleanAbandonedParts();
        Files.createFile(part);
      } else if (!Files.isRegularFile(part) || Files.size(part) != offset) {
        return HttpResponse.json(request, Map.of("error", "Unexpected upload offset or target")).setStatus(409);
      }
      try {
        Files.write(part, data, StandardOpenOption.APPEND);
      } catch (IOException e) {
        Files.deleteIfExists(part);
        throw e;
      }
      long next = offset + data.length;
      if (next < size) {
        return HttpResponse.json(request, Map.of("upload_id", id, "offset", Math.toIntExact(next)));
      }
    }
    // Do not hold the append lock while sending the completed file to R2.
    try {
      return publish(request, lesson, id, RequestBody.fromFile(part), Math.toIntExact(size));
    } finally {
      Files.deleteIfExists(part);
    }
  }

  private void cleanAbandonedParts() throws IOException {
    long cutoff = System.currentTimeMillis() - 86_400_000L;
    try (var parts = Files.newDirectoryStream(PARTS, "*.part")) {
      for (Path part : parts) {
        if (Files.getLastModifiedTime(part).toMillis() < cutoff) {
          Files.deleteIfExists(part);
        }
      }
    }
  }
}
