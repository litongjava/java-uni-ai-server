package nexus.io.platform.uni.handler;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import nexus.io.model.upload.UploadFile;
import nexus.io.platform.uni.consts.UniConsts;
import nexus.io.tio.http.common.HttpMethod;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.server.handler.HttpRequestHandler;

public class VideoUploadHandler implements HttpRequestHandler {
  private static final String TOKEN = System.getenv().getOrDefault("VIDEO_UPLOAD_TOKEN", "123456");
  static final Path DIRECTORY = Path.of(UniConsts.DATA_DIR, "videos");

  private static final long MAX_SIZE = 1L << 30;
  private static final Path PARTS = DIRECTORY.resolve(".parts");

  @Override
  public HttpResponse handle(HttpRequest request) throws IOException {
    if (request.getMethod() != HttpMethod.POST) {
      return HttpResponse.json(request, Map.of("error", "POST required")).setStatus(405);
    }
    if (TOKEN.isBlank() || !TOKEN.equals(request.getHeader("token"))) {
      return HttpResponse.json(request, Map.of("error", "Invalid token")).setStatus(401);
    }
    String size = request.getHeader("upload-size");
    if (size != null) {
      try {
        return append(request, Long.parseLong(size), Long.parseLong(request.getHeader("upload-offset")));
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
    if (file.getName() == null || !file.getName().toLowerCase(Locale.ROOT).endsWith(".mp4")
        || !isMp4(data)) {
      return HttpResponse.json(request, Map.of("error", "MP4 required")).setStatus(415);
    }
    if (data.length > MAX_SIZE) {
      return HttpResponse.json(request, Map.of("error", "Maximum size is 1 GiB")).setStatus(413);
    }
    Files.createDirectories(DIRECTORY);
    String name = UUID.randomUUID() + ".mp4";
    Files.write(DIRECTORY.resolve(name), data, StandardOpenOption.CREATE_NEW);
    return receipt(request, name, data.length);
  }

  private HttpResponse receipt(HttpRequest request, String name, int size) {
    return HttpResponse.json(request, Map.of("filename", name, "size", size,
        "url", "https://tts.study11.ai/videos/" + name));
  }

  private static boolean isMp4(byte[] data) {
    return data.length >= 12 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p';
  }

  // Serialize offset checks and writes so duplicate requests cannot append twice.
  private synchronized HttpResponse append(HttpRequest request, long size, long offset) throws IOException {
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
      Files.createDirectories(PARTS);
      long cutoff = System.currentTimeMillis() - 86_400_000L;
      try (var parts = Files.newDirectoryStream(PARTS, "*.part")) {
        for (Path part : parts) {
          if (Files.getLastModifiedTime(part).toMillis() < cutoff) {
            Files.deleteIfExists(part);
          }
        }
      }
      id = UUID.randomUUID().toString();
    } else if (id == null || !id.matches("[0-9a-f-]{36}")) {
      return HttpResponse.json(request, Map.of("error", "Invalid upload ID")).setStatus(400);
    }
    Path part = PARTS.resolve(id + "-" + size + ".part");
    if (offset == 0) {
      Files.write(part, data, StandardOpenOption.CREATE_NEW);
    } else {
      if (!Files.exists(part) || Files.size(part) != offset) {
        return HttpResponse.json(request, Map.of("error", "Unexpected upload offset")).setStatus(409);
      }
      Files.write(part, data, StandardOpenOption.APPEND);
    }
    long next = offset + data.length;
    if (next < size) {
      return HttpResponse.json(request, Map.of("upload_id", id, "offset", Math.toIntExact(next)));
    }
    String name = id + ".mp4";
    Files.move(part, DIRECTORY.resolve(name));
    return receipt(request, name, Math.toIntExact(size));
  }
}
