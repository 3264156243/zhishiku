package cn.zhixu.knowledge.processing;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfficeArchiveTest {
  @TempDir Path folder;
  static final byte[] XML = "<?xml version=\"1.0\"?><document/>".getBytes(StandardCharsets.UTF_8);

  Path zip(Map<String, byte[]> extra) throws Exception {
    Path path = folder.resolve(UUID.randomUUID() + ".zip");
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      for (String name : List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml"))
        write(archive, name, XML);
      for (var entry : extra.entrySet()) write(archive, entry.getKey(), entry.getValue());
    }
    return path;
  }

  void write(ZipOutputStream archive, String name, byte[] value) throws Exception {
    archive.putNextEntry(new ZipEntry(name));
    archive.write(value);
    archive.closeEntry();
  }

  int failure(Path path) {
    return assertThrows(ApiException.class, () -> DocumentFormat.inspect("资料.docx", path)).status;
  }

  @Test
  void normalOfficePackagesAndExternalHyperlinksRemainSupported() throws Exception {
    var path =
        zip(
            Map.of(
                "word/_rels/document.xml.rels",
                "<Relationships><Relationship Target=\"https://example.com/\" TargetMode=\"External\"/></Relationships>"
                    .getBytes()));
    assertEquals("docx", DocumentFormat.inspect("资料.docx", path).extension());
  }

  @Test
  void allThreeOfficeFormatsRequireTheirOwnEntryPoint() throws Exception {
    for (String extension : List.of("docx", "xlsx", "pptx")) {
      String marker =
          switch (extension) {
            case "docx" -> "word/document.xml";
            case "xlsx" -> "xl/workbook.xml";
            default -> "ppt/presentation.xml";
          };
      Path path = folder.resolve(extension + ".zip");
      try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
        for (String name : List.of("[Content_Types].xml", "_rels/.rels", marker))
          write(archive, name, XML);
      }
      assertEquals(extension, DocumentFormat.inspect("资料." + extension, path).extension());
    }
    assertThrows(ApiException.class, () -> DocumentFormat.inspect("伪装.xlsx", zip(Map.of())));
  }

  @Test
  void spreadsheetMacrosDisguisedAsXlsxAreRejectedAtAdmission() throws Exception {
    for (String name : List.of("xl/vbaProject.bin", "xl/macrosheets/sheet1.xml")) {
      var path =
          zip(
              Map.of(
                  "xl/workbook.xml", XML, name, name.endsWith(".xml") ? XML : new byte[] {1, 2}));
      var error = assertThrows(ApiException.class, () -> DocumentFormat.inspect("伪装.xlsx", path));
      assertEquals(415, error.status);
      assertTrue(error.getMessage().contains("宏"));
    }
  }

  @Test
  void pathTraversalAbsolutePathsAndCaseCollisionsAreRejected() throws Exception {
    for (String name :
        List.of(
            "../escaped.bin",
            "/absolute.bin",
            "word/../outside.bin",
            "word\\bad.bin",
            "word//bad.bin",
            "C:bad.bin",
            "WORD/document.xml"))
      assertEquals(415, failure(zip(Map.of(name, new byte[] {1}))), name);
  }

  @Test
  void missingOpcMetadataAndBrokenXmlAreRejected() throws Exception {
    Path path = folder.resolve("incomplete.zip");
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      write(archive, "word/document.xml", XML);
    }
    assertEquals(415, failure(path));
    assertEquals(415, failure(zip(Map.of("word/broken.xml", "<unclosed>".getBytes()))));
  }

  @Test
  void dtdAndEntitiesNeverFetchExternalResources() throws Exception {
    var requests = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          exchange.sendResponseHeaders(200, -1);
          exchange.close();
        });
    server.start();
    try {
      for (String xml :
          List.of(
              "<!DOCTYPE document [<!ENTITY item 'expanded'>]><document>&item;</document>",
              "<!DOCTYPE document SYSTEM 'http://127.0.0.1:"
                  + server.getAddress().getPort()
                  + "/external'><document/>"))
        assertEquals(
            415, failure(zip(Map.of("word/unsafe.xml", xml.getBytes(StandardCharsets.UTF_8)))));
      assertEquals(0, requests.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void anOversizedCompressedPartIsRejectedBeforeParsing() throws Exception {
    Path path = folder.resolve("large.zip");
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      for (String name : List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml"))
        write(archive, name, XML);
      archive.putNextEntry(new ZipEntry("word/media/large.bin"));
      byte[] block = new byte[8192];
      long remaining = OfficeArchive.PART_LIMIT + 1;
      while (remaining > 0) {
        int count = (int) Math.min(block.length, remaining);
        archive.write(block, 0, count);
        remaining -= count;
      }
      archive.closeEntry();
    }
    assertEquals(413, failure(path));
  }

  @Test
  void tooManyEntriesAreRejectedWithoutAnUnboundedNameSet() throws Exception {
    Path path = folder.resolve("many.zip");
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      for (String name : List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml"))
        write(archive, name, XML);
      for (int index = 0; index < OfficeArchive.ENTRY_LIMIT; index++)
        write(archive, "word/media/" + index + ".bin", new byte[0]);
    }
    assertEquals(413, failure(path));
  }

  @Test
  void totalInflatedSizeAcrossPartsIsBounded() throws Exception {
    Path path = folder.resolve("total.zip");
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      for (String name : List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml"))
        write(archive, name, XML);
      byte[] block = new byte[65536];
      for (int part = 0; part < 9; part++) {
        archive.putNextEntry(new ZipEntry("word/media/" + part + ".bin"));
        for (long count = 0; count < OfficeArchive.PART_LIMIT; count += block.length)
          archive.write(block);
        archive.closeEntry();
      }
    }
    assertEquals(413, failure(path));
  }

  @Test
  void crcMismatchInNonXmlResourcesIsRejected() throws Exception {
    Path path = folder.resolve("crc.zip");
    byte[] body = "UNIQUE-FIXTURE-PAYLOAD".getBytes();
    try (var archive = new ZipOutputStream(Files.newOutputStream(path))) {
      for (String name : List.of("[Content_Types].xml", "_rels/.rels", "word/document.xml"))
        write(archive, name, XML);
      var entry = new ZipEntry("word/media/test.bin");
      var crc = new CRC32();
      crc.update(body);
      entry.setMethod(ZipEntry.STORED);
      entry.setSize(body.length);
      entry.setCrc(crc.getValue());
      archive.putNextEntry(entry);
      archive.write(body);
      archive.closeEntry();
    }
    byte[] zip = Files.readAllBytes(path);
    int position = indexOf(zip, body);
    assertTrue(position > 0);
    zip[position] ^= 1;
    Files.write(path, zip);
    assertEquals(415, failure(path));
  }

  int indexOf(byte[] source, byte[] value) {
    outer:
    for (int i = 0; i <= source.length - value.length; i++) {
      for (int j = 0; j < value.length; j++) if (source[i + j] != value[j]) continue outer;
      return i;
    }
    return -1;
  }
}
