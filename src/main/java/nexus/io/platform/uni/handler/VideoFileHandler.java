package nexus.io.platform.uni.handler;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import nexus.io.tio.boot.utils.HttpFileDataUtils;
import nexus.io.tio.http.common.HttpMethod;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.server.handler.HttpRequestHandler;

public class VideoFileHandler implements HttpRequestHandler {
  private static final Pattern VIDEO = Pattern.compile(
      "/videos/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.mp4)");

  @Override
  public HttpResponse handle(HttpRequest request) throws Exception {
    HttpResponse response = new HttpResponse(request);
    if (request.getMethod() != HttpMethod.GET && request.getMethod() != HttpMethod.HEAD) {
      return response.setStatus(405);
    }
    Matcher match = VIDEO.matcher(request.getRequestLine().getPath());
    if (!match.matches()) {
      return response.setStatus(404);
    }
    File file = VideoUploadHandler.DIRECTORY.resolve(match.group(1)).toFile();
    if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
      return response.setStatus(404);
    }
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("Cache-Control", "private, no-store");
    String range = request.getHeader("range");
    if (range != null) {
      return HttpFileDataUtils.handleRangeRequest(response, file, range, file.length(), "video/mp4");
    }
    return HttpFileDataUtils.handleFullFileRequest(response, file, file.length(), "video/mp4");
  }
}
