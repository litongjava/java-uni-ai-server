package nexus.io.platform.uni.services;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

public final class R2VideoStore {
  private static final String BUCKET = "study11";
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private S3Client client;

  private synchronized S3Client client() throws IOException {
    if (client != null) {
      return client;
    }
    Properties config = new Properties();
    Path path = Path.of("r2.properties");
    if (Files.exists(path)) {
      try (var stream = Files.newInputStream(path)) {
        config.load(stream);
      }
    }
    String account = System.getenv().getOrDefault("R2_ACCOUNT_ID", config.getProperty("R2_ACCOUNT_ID"));
    String access = System.getenv().getOrDefault("R2_ACCESS_KEY_ID", config.getProperty("R2_ACCESS_KEY_ID"));
    String secret = System.getenv().getOrDefault("R2_SECRET_ACCESS_KEY", config.getProperty("R2_SECRET_ACCESS_KEY"));
    if (account == null || !account.matches("[a-f0-9]{32}") || access == null || secret == null) {
      throw new IOException("Missing R2 configuration");
    }
    client = S3Client.builder().region(Region.of("auto"))
        .endpointOverride(URI.create("https://" + account + ".r2.cloudflarestorage.com"))
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(access, secret)))
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).chunkedEncodingEnabled(false).build())
        .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(150))).build();
    return client;
  }

  public String upload(String key, RequestBody body, long size) throws IOException, InterruptedException {
    // The precondition belongs on PUT itself: two render jobs can finish at the same time.
    String mediaType = key.endsWith(".jpg") ? "image/jpeg" : "video/mp4";
    PutObjectRequest put = PutObjectRequest.builder().bucket(BUCKET).key(key).contentType(mediaType)
        .overrideConfiguration(c -> c.putHeader("If-None-Match", "*")).build();
    String etag = client().putObject(put, body).eTag();
    String url = "https://study11.ai/videos/" + key;
    HttpRequest head = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(6))
        .method("HEAD", HttpRequest.BodyPublishers.noBody()).build();
    // An edge may still be serving the previous Worker. Never replay the PUT here.
    String reason = "unreachable";
    for (int attempt = 0; attempt < 3; attempt++) {
      if (attempt > 0) {
        Thread.sleep(500L * attempt);
      }
      try {
        var response = HTTP.send(head, HttpResponse.BodyHandlers.discarding());
        var headers = response.headers();
        if (response.statusCode() != 200) {
          reason = "HTTP " + response.statusCode();
        } else if (!Long.toString(size).equals(headers.firstValue("Content-Length").orElse(""))) {
          reason = "size mismatch";
        } else if (!mediaType.equals(headers.firstValue("Content-Type").orElse(""))) {
          reason = "invalid content type";
        } else if (etag == null || !etag.equals(headers.firstValue("ETag").orElse(""))) {
          reason = "ETag mismatch";
        } else {
          return url;
        }
      } catch (IOException e) {
        reason = "network error";
      }
    }
    throw new VerificationException(reason);
  }

  public static final class VerificationException extends IOException {
    VerificationException(String reason) {
      super("R2 stored the file but public verification failed: " + reason);
    }
  }
}
