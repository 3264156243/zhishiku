package cn.zhixu.knowledge.web;

import cn.zhixu.knowledge.storage.DownloadTarget;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

final class DownloadResponse {
  private DownloadResponse() {}

  static DownloadTarget target(HttpServletResponse response) {
    return (filename, length) -> {
      response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
      response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
      response.setHeader(
          HttpHeaders.CONTENT_DISPOSITION,
          ContentDisposition.attachment()
              .filename(filename, StandardCharsets.UTF_8)
              .build()
              .toString());
      response.setContentLengthLong(length);
      return response.getOutputStream();
    };
  }
}
