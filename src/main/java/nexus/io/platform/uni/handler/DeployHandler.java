package nexus.io.platform.uni.handler;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import nexus.io.tio.http.common.HttpMethod;
import nexus.io.tio.http.common.HttpRequest;
import nexus.io.tio.http.common.HttpResponse;
import nexus.io.tio.http.server.handler.HttpRequestHandler;

public class DeployHandler implements HttpRequestHandler {
  private static final Path DIGEST = Path.of("deploy.sha256");
  private final LinkedHashMap<String, Map<String, Object>> jobs = new LinkedHashMap<>();
  private boolean running;

  @Override
  public synchronized HttpResponse handle(HttpRequest request) throws Exception {
    if (!Files.isRegularFile(DIGEST)) {
      return HttpResponse.json(request, Map.of("error", "Deployment disabled")).setStatus(503);
    }
    String token = request.getHeader("token");
    byte[] expected = HexFormat.of().parseHex(Files.readString(DIGEST).trim());
    if (token == null || token.isBlank() || !MessageDigest.isEqual(expected,
        MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)))) {
      return HttpResponse.json(request, Map.of("error", "Invalid deployment token")).setStatus(401);
    }
    if (request.getRequestLine().getPath().endsWith("/status")) {
      if (request.getMethod() != HttpMethod.GET) {
        return HttpResponse.json(request, Map.of("error", "GET required")).setStatus(405);
      }
      var job = jobs.get(request.getParam("task_id"));
      if (job == null) {
        return HttpResponse.json(request, Map.of("error", "Unknown deployment")).setStatus(404);
      }
      HttpResponse response = HttpResponse.json(request, job);
      response.setHeader("Cache-Control", "no-store");
      return response;
    }
    if (request.getMethod() != HttpMethod.POST) {
      return HttpResponse.json(request, Map.of("error", "POST required")).setStatus(405);
    }
    if (running) {
      return HttpResponse.json(request, Map.of("error", "Deployment in progress")).setStatus(409);
    }
    String id = UUID.randomUUID().toString();
    Map<String, Object> job = Map.of("task_id", id, "status", "running");
    if (jobs.size() >= 50) {
      jobs.pollFirstEntry();
    }
    jobs.put(id, job);
    running = true;
    Thread.startVirtualThread(() -> deploy(id));
    return HttpResponse.json(request, job).setStatus(202);
  }

  private void deploy(String id) {
    Map<String, Object> result = Map.of("task_id", id, "status", "failed", "message", "Check deployment service");
    try {
      // The helper and account are fixed. Never forward HTTP input or service credentials.
      var builder = new ProcessBuilder("/usr/sbin/runuser", "-u", "dev", "--", "/usr/bin/python3", "-I",
          "/data/apps/java-uni-ai-server/deploy_site.py");
      builder.environment().clear();
      builder.redirectError(ProcessBuilder.Redirect.DISCARD);
      Process process = builder.start();
      if (!process.waitFor(12, TimeUnit.MINUTES)) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
      } else {
        String output = new String(process.getInputStream().readNBytes(200), StandardCharsets.UTF_8).trim();
        if (process.exitValue() == 0 && output.matches("[a-f0-9]{40} [0-9]{1,7}")) {
          String[] fields = output.split(" ");
          result = Map.of("task_id", id, "status", "success", "commit", fields[0],
              "lessons", Integer.parseInt(fields[1]), "url", "https://study11.ai");
        } else if (output.matches("[a-z_]{1,48}")) {
          result = Map.of("task_id", id, "status", "failed", "message", output);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (java.io.IOException e) {
      // Keep the generic failure response; do not return process details to callers.
    } finally {
      synchronized (this) {
        jobs.put(id, result);
        running = false;
      }
    }
  }
}
