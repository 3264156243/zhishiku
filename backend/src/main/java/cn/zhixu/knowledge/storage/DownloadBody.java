package cn.zhixu.knowledge.storage;

import cn.zhixu.knowledge.common.ApiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Request-scoped verified source. Never closes the caller-owned response stream. */
public record DownloadBody(InputStream input, long length) implements AutoCloseable {
  static MessageDigest digest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }

  static void requireIntegrity(long actual, long expected, byte[] hash, String expectedHash) {
    if (actual != expected
        || expectedHash == null
        || !HexFormat.of().formatHex(hash).equalsIgnoreCase(expectedHash))
      throw new ApiException(503, "原文件完整性校验失败，请联系管理员核查存储");
  }

  public static DownloadBody inline(byte[] bytes, long length, String sha256) {
    DownloadBudget.beforeResponse();
    if (bytes == null) throw new ApiException(503, "原文件暂不可用，请联系管理员核查存储");
    requireIntegrity(bytes.length, length, digest().digest(bytes), sha256);
    DownloadBudget.beforeResponse();
    return new DownloadBody(new ByteArrayInputStream(bytes), length);
  }

  public void writeTo(String filename, DownloadTarget target) throws IOException {
    DownloadBudget.beforeResponse();
    var output = target.begin(filename, length);
    DownloadBudget.duringTransfer();
    byte[] buffer = new byte[65536];
    long written = 0;
    int count;
    while ((count = input.read(buffer)) != -1) {
      DownloadBudget.duringTransfer();
      written += count;
      if (written > length) throw new IOException("Original size changed during download");
      output.write(buffer, 0, count);
      DownloadBudget.duringTransfer();
    }
    if (written != length) throw new IOException("Original size changed during download");
    // Surface a client disconnect before recording server-side completed delivery.
    DownloadBudget.duringTransfer();
    output.flush();
    DownloadBudget.duringTransfer();
  }

  @Override
  public void close() throws IOException {
    input.close();
  }
}
