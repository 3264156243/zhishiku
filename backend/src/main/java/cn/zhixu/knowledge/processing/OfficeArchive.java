package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.ZipFile;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;

/** Passive package validation; never extracts files or resolves external XML resources. */
final class OfficeArchive {
  static final long PART_LIMIT = 32L * 1024 * 1024;
  static final long TOTAL_LIMIT = 256L * 1024 * 1024;
  static final int ENTRY_LIMIT = 10000;

  static void inspect(Path path, String marker) throws IOException {
    var names = new HashSet<String>();
    long[] total = {0};
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    var xml = XMLInputFactory.newFactory();
    xml.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    xml.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    xml.setXMLResolver(
        (publicId, systemId, base, namespace) -> {
          throw new XMLStreamException("External resources are not allowed");
        });
    try (var archive = new ZipFile(path.toFile())) {
      var entries = archive.entries();
      long declared = 0;
      while (entries.hasMoreElements()) {
        var entry = entries.nextElement();
        String name = entry.getName();
        String canonical = name.toLowerCase(Locale.ROOT);
        if (marker.equals("xl/workbook.xml")
            && (canonical.equals("xl/vbaproject.bin") || canonical.startsWith("xl/macrosheets/"))) {
          throw new ApiException(415, "文件包含宏或宏表，请另存为不含宏的XLSX");
        }
        String normalized =
            entry.isDirectory() ? canonical.substring(0, canonical.length() - 1) : canonical;
        if (names.size() >= ENTRY_LIMIT) limit();
        if (normalized.isEmpty()
            || normalized.startsWith("/")
            || normalized.contains("\\")
            || normalized.contains(":")
            || normalized.codePoints().anyMatch(Character::isISOControl)
            || java.util.Arrays.stream(normalized.split("/", -1))
                .anyMatch(part -> part.isEmpty() || part.equals(".") || part.equals(".."))
            || !names.add(normalized)) invalid();
        if (entry.getMethod() != 0 && entry.getMethod() != 8) invalid();
        if (entry.getSize() < 0
            || entry.getSize() > PART_LIMIT
            || (declared += entry.getSize()) > TOTAL_LIMIT) limit();
        try (var raw = archive.getInputStream(entry);
            var input = new CheckedPart(raw, total, deadline)) {
          if (!entry.isDirectory() && (canonical.endsWith(".xml") || canonical.endsWith(".rels"))) {
            try {
              var reader = xml.createXMLStreamReader(input);
              try {
                while (reader.hasNext()) {
                  int event = reader.next();
                  if (event == XMLStreamConstants.DTD
                      || event == XMLStreamConstants.ENTITY_REFERENCE) invalid();
                }
              } finally {
                reader.close();
              }
            } catch (XMLStreamException error) {
              throw new ApiException(415, "办公文档XML结构无效或包含不支持的实体声明");
            }
          }
          byte[] block = new byte[8192];
          while (input.read(block) != -1) {}
          if (input.bytes != entry.getSize() || input.crc.getValue() != entry.getCrc()) invalid();
        }
      }
      for (String required : java.util.List.of(marker, "[Content_Types].xml", "_rels/.rels")) {
        var part = archive.getEntry(required);
        if (part == null || part.isDirectory()) invalid();
      }
    }
  }

  private static void invalid() {
    throw new ApiException(415, "办公文档压缩结构无效，请检查原文件");
  }

  private static void limit() {
    throw new ApiException(413, "办公文档解压内容超出处理上限，请拆分资料");
  }

  private static final class CheckedPart extends FilterInputStream {
    final long[] total;
    final long deadline;
    final CRC32 crc = new CRC32();
    long bytes;

    CheckedPart(InputStream input, long[] total, long deadline) {
      super(input);
      this.total = total;
      this.deadline = deadline;
    }

    void check(int count) {
      if (System.nanoTime() - deadline >= 0) throw new ApiException(422, "办公文档结构校验超时，请拆分资料");
      if (count > 0 && ((bytes += count) > PART_LIMIT || (total[0] += count) > TOTAL_LIMIT))
        limit();
    }

    @Override
    public void close() {
      // StAX may close its input at end-of-document. The owning scope closes the raw stream.
    }

    @Override
    public int read() throws IOException {
      check(0);
      int value = in.read();
      if (value != -1) {
        check(1);
        crc.update(value);
      }
      return value;
    }

    @Override
    public int read(byte[] block, int offset, int length) throws IOException {
      check(0);
      int count = in.read(block, offset, length);
      if (count > 0) {
        check(count);
        crc.update(block, offset, count);
      }
      return count;
    }
  }
}
