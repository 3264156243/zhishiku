package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.storage.DownloadBudget;
import cn.zhixu.knowledge.storage.DownloadTarget;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Stages a small archive in memory, so a failed original never yields a partial download. */
final class NoteExportArchive implements AutoCloseable {
  private static final long MAX_ORIGINAL_BYTES = 16L * 1024 * 1024;
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final ZipOutputStream zip = new ZipOutputStream(bytes);
  private long originalBytes;

  NoteExportArchive() {
    zip.setLevel(Deflater.BEST_SPEED);
  }

  static void requireCapacity(long bytes) {
    if (bytes < 0 || bytes > MAX_ORIGINAL_BYTES)
      throw new ApiException(413, "附件合计超过16 MiB，请单独下载原件或导出Markdown");
  }

  void markdown(String name, byte[] content) throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    zip.write(content);
    zip.closeEntry();
  }

  DownloadTarget attachment(String path) {
    return (filename, length) -> {
      if (length < 0) throw new IOException("Invalid original length");
      requireCapacity(originalBytes + length);
      originalBytes += length;
      zip.putNextEntry(new ZipEntry(path));
      return zip;
    };
  }

  void finishAttachment() throws IOException {
    zip.closeEntry();
  }

  void deliver(String name, DownloadTarget target) throws IOException {
    zip.finish();
    DownloadBudget.beforeResponse();
    var output = target.begin(name, bytes.size());
    bytes.writeTo(output);
    output.flush();
    DownloadBudget.duringTransfer();
  }

  @Override
  public void close() throws IOException {
    zip.close();
  }
}
