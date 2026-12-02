package cn.zhixu.knowledge.integration;

import cn.zhixu.knowledge.common.ApiException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class LocalConnectorSource {
  record Change(String id, String filename, String hash, byte[] bytes) {
    boolean deletion() {
      return filename == null;
    }
  }

  record Batch(long before, long after, String digest, List<Change> changes) {}

  private static final int MIB = 1024 * 1024;
  private static final String IDENTIFIER = "[a-z0-9][a-z0-9_-]{0,63}";
  private static final String FILENAME = "[a-zA-Z0-9][a-zA-Z0-9_-]{0,100}\\.(txt|md)";
  private final Path directory;
  private final ObjectMapper mapper;
  private final long library;
  private final String sourceId;

  LocalConnectorSource(
      ObjectMapper mapper,
      @Value("${knowledge.connector.directory:}") String directory,
      @Value("${knowledge.connector.library-id:0}") long library,
      @Value("${knowledge.connector.source-id:}") String sourceId) {
    this.mapper = mapper;
    this.library = library;
    this.sourceId = sourceId;
    if (directory.isBlank() && library == 0 && sourceId.isBlank()) {
      this.directory = null;
    } else {
      try {
        Path configured = Path.of(directory);
        if (!configured.isAbsolute() || library < 1 || !sourceId.matches(IDENTIFIER))
          throw new IllegalArgumentException();
        this.directory = configured.normalize();
      } catch (IllegalArgumentException failure) {
        throw new IllegalArgumentException(
            "Connector requires an absolute directory, library ID and source ID");
      }
    }
  }

  boolean configured() {
    return directory != null;
  }

  long library() {
    return library;
  }

  String sourceId() {
    return sourceId;
  }

  Batch read() {
    try {
      if (!directory.toRealPath().equals(directory.toRealPath(LinkOption.NOFOLLOW_LINKS))
          || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw invalid();
      byte[] manifest = file("changes.json", 32 * 1024);
      var root =
          mapper
              .readerFor(JsonNode.class)
              .with(
                  DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                  DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
              .<JsonNode>readValue(manifest);
      var entries = root.path("changes");
      long before = sequence(root.path("from")), after = sequence(root.path("to"));
      if (!root.isObject()
          || root.size() != 4
          || !sourceId.equals(root.path("source").textValue())
          || before == Long.MAX_VALUE
          || after != before + 1
          || !entries.isArray()
          || entries.size() > 20) throw invalid();
      List<Change> changes = new ArrayList<>();
      var seen = new HashSet<String>();
      int remaining = 8 * MIB;
      for (var entry : entries) {
        String id = entry.path("id").asText("");
        String op = entry.path("op").asText("");
        if (!entry.isObject()
            || !entry.path("id").isTextual()
            || !id.matches(IDENTIFIER)
            || !seen.add(id)) throw invalid();
        if (op.equals("delete") && entry.size() == 2) {
          changes.add(new Change(id, null, null, null));
        } else if (op.equals("upsert") && entry.size() == 4) {
          String name = entry.path("file").asText("");
          String hash = entry.path("sha256").asText("");
          if (!name.matches(FILENAME) || !hash.matches("[a-f0-9]{64}")) throw invalid();
          byte[] bytes = file(name, Math.min(MIB, remaining));
          if (bytes.length == 0 || !digest(bytes).equals(hash))
            throw new ApiException(400, "同步文件为空或校验值不符");
          remaining -= bytes.length;
          changes.add(new Change(id, name, hash, bytes));
        } else {
          throw invalid();
        }
      }
      return new Batch(before, after, digest(manifest), List.copyOf(changes));
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      throw invalid();
    } catch (IOException | SecurityException failure) {
      throw new ApiException(422, "同步目录、清单或文件不可读取");
    }
  }

  private byte[] file(String name, int limit) throws IOException {
    var path = directory.resolve(name);
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw invalid();
    try (var stream =
        Channels.newInputStream(
            Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
      byte[] bytes = stream.readNBytes(limit + 1);
      if (bytes.length > limit) throw new ApiException(400, "同步清单、文件或批次超出长度限制");
      return bytes;
    }
  }

  private static long sequence(JsonNode number) {
    if (!number.isIntegralNumber() || !number.canConvertToLong() || number.longValue() < 0)
      throw invalid();
    return number.longValue();
  }

  private static ApiException invalid() {
    return new ApiException(400, "同步目录或增量清单不符合约定");
  }

  private static String digest(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
