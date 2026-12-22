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
  private static final Path DIRECTORY = Path.of(UniConsts.DATA_DIR, "videos");

  @Override
  public HttpResponse handle(HttpRequest request) throws IOException {
    if (request.getMethod() != HttpMethod.POST) {
      return HttpResponse.json(request, Map.of("error", "POST required")).setStatus(405);
    }
    if (TOKEN.isBlank() || !TOKEN.equals(request.getHeader("token"))) {
      return HttpResponse.json(request, Map.of("error", "Invalid token")).setStatus(401);
    }
    Object[] files = request.getParams().get("file");
    if (files == null || files.length != 1 || !(files[0] instanceof UploadFile file)
        || file.getData() == null || file.getData().length == 0) {
      return HttpResponse.json(request, Map.of("error", "One non-empty file required")).setStatus(400);
    }
    byte[] data = file.getData();
    if (file.getName() == null || !file.getName().toLowerCase(Locale.ROOT).endsWith(".mp4")
        || data.length < 12 || data[4] != 'f' || data[5] != 't' || data[6] != 'y' || data[7] != 'p') {
      return HttpResponse.json(request, Map.of("error", "MP4 required")).setStatus(415);
    }
    Files.createDirectories(DIRECTORY);
    String name = UUID.randomUUID() + ".mp4";
    Files.write(DIRECTORY.resolve(name), data, StandardOpenOption.CREATE_NEW);
    return HttpResponse.json(request, Map.of("filename", name, "size", data.length));
  }
}
