package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.common.ApiException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

public record DocumentFormat(String extension, String mediaType) {
  public static DocumentFormat inspect(String filename, Path path) {
    if (filename == null
        || filename.isBlank()
        || filename.lastIndexOf('.') < 1
        || filename.length() > 255
        || filename.contains("/")
        || filename.contains("\\")) {
      throw new ApiException(400, "文件名不合法");
    }
    String extension = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    try (var stream = Files.newInputStream(path)) {
      byte[] header = stream.readNBytes(8);
      return switch (extension) {
        case "pdf" -> {
          require(starts(header, new byte[] {37, 80, 68, 70, 45}));
          yield new DocumentFormat(extension, "application/pdf");
        }
        case "png" -> {
          require(starts(header, new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10}));
          yield new DocumentFormat(extension, "image/png");
        }
        case "jpg", "jpeg" -> {
          require(starts(header, new byte[] {(byte) 255, (byte) 216}));
          yield new DocumentFormat("jpg", "image/jpeg");
        }
        case "docx", "xlsx", "pptx" -> inspectOffice(extension, path);
        default -> throw new ApiException(415, "支持PDF、DOCX、XLSX、PPTX、TXT、MD、PNG和JPG文件");
      };
    } catch (IOException exception) {
      throw new ApiException(400, "文件结构无法识别，请检查原文件");
    }
  }

  private static DocumentFormat inspectOffice(String extension, Path path) throws IOException {
    String marker =
        switch (extension) {
          case "docx" -> "word/document.xml";
          case "xlsx" -> "xl/workbook.xml";
          default -> "ppt/presentation.xml";
        };
    OfficeArchive.inspect(path, marker);
    String subtype =
        switch (extension) {
          case "docx" -> "wordprocessingml.document";
          case "xlsx" -> "spreadsheetml.sheet";
          default -> "presentationml.presentation";
        };
    return new DocumentFormat(
        extension, "application/vnd.openxmlformats-officedocument." + subtype);
  }

  private static boolean starts(byte[] actual, byte[] expected) {
    if (actual.length < expected.length) return false;
    for (int index = 0; index < expected.length; index++)
      if (actual[index] != expected[index]) return false;
    return true;
  }

  private static void require(boolean valid) {
    if (!valid) throw new ApiException(415, "文件内容与扩展名不一致");
  }
}
