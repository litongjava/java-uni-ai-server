package nexus.io.platform.uni.config;

import java.io.File;

import nexus.io.platform.uni.consts.UniConsts;
import nexus.io.platform.uni.handler.DeployHandler;
import nexus.io.platform.uni.handler.SubtitleHandler;
import nexus.io.platform.uni.handler.TTSHandler;
import nexus.io.platform.uni.handler.TTSStreamHandler;
import nexus.io.platform.uni.handler.VideoFileHandler;
import nexus.io.platform.uni.handler.VideoUploadHandler;
import nexus.io.tio.boot.server.TioBootServer;
import nexus.io.tio.http.server.router.HttpRequestRouter;

public class UniAiAppConfig {

  public void config() {
    new File(UniConsts.DATA_DIR, "audio").mkdirs();
    DbTables.init();
    // 获取 HTTP 请求路由器
    TioBootServer server = TioBootServer.me();
    HttpRequestRouter r = server.getRequestRouter();

    if (r != null) {
      TTSHandler ttsHandler = new TTSHandler();
      r.add("/api/manim/tts", ttsHandler);
      r.add("/api/tts", ttsHandler);
      
      //EmptyTTSHandler emptyTTSHandler = new EmptyTTSHandler();
      r.add("/api/mv/tts", ttsHandler);
      
      SubtitleHandler subtitleHandler = new SubtitleHandler();
      r.add("/subtitle", subtitleHandler);
      VideoUploadHandler upload = new VideoUploadHandler();
      r.add("/api/upload", upload);
      r.add("/api/upload/image", upload);
      DeployHandler deploy = new DeployHandler();
      r.add("/api/deploy", deploy);
      r.add("/api/deploy/status", deploy);
      r.add("/videos/**", new VideoFileHandler());
      
      TTSStreamHandler ttsStreamHandler = new TTSStreamHandler();
      r.add("/api/mv/tts/stream", ttsStreamHandler);
    }
  }
}
