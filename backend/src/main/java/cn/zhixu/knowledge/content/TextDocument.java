package cn.zhixu.knowledge.content;

import cn.zhixu.knowledge.common.ApiException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

public record TextDocument(String title, String text, String sha256) {
  public record Source(byte[] inlineBytes, String objectKey) {}

  public Source store(byte[] bytes, cn.zhixu.knowledge.storage.LocalObjectStore storage) {
    if (bytes.length <= 262144) return new Source(bytes, null);
    var object = storage.put(new java.io.ByteArrayInputStream(bytes));
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) storage.remove(object.key());
              }
            });
    return new Source(new byte[0], object.key());
  }

  public static TextDocument inspect(String filename, byte[] bytes) {
    if (filename == null
        || filename.isBlank()
        || filename.length() > 255
        || filename.contains("/")
        || filename.contains("\\")) throw new ApiException(400, "文件名不合法");
    String lower = filename.toLowerCase(Locale.ROOT);
    if (!lower.endsWith(".txt") && !lower.endsWith(".md"))
      throw new ApiException(415, "文本修订支持UTF-8编码的TXT和MD文件");
    if (bytes.length == 0 || bytes.length > 100L * 1024 * 1024)
      throw new ApiException(400, "文件须非空且不超过100MiB");
    String text;
    String sha;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (Exception failure) {
      throw new ApiException(400, "文件不是有效UTF-8文本，请转换编码后重试");
    }
    if (text.codePoints()
        .anyMatch(
            value ->
                value == 0
                    || (Character.isISOControl(value)
                        && value != '\n'
                        && value != '\r'
                        && value != '\t'))) throw new ApiException(400, "文本包含二进制或不支持的控制字符");
    String title = filename.substring(0, filename.lastIndexOf('.'));
    if (title.isBlank() || title.length() > 200) throw new ApiException(400, "文件标题需1至200字符");
    return new TextDocument(title, text, sha);
  }
}
