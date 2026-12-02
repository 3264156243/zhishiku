package cn.zhixu.knowledge.storage;

import cn.zhixu.knowledge.common.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class LocalObjectStore {
  public record StoredObject(String key, String sha256, long size) {}

  private final Path root;

  public LocalObjectStore(@Value("${knowledge.storage.root:../.local/storage}") String location)
      throws IOException {
    root = Path.of(location).toAbsolutePath().normalize();
    Files.createDirectories(root);
  }

  public StoredObject put(InputStream source) {
    return put(source, 100L * 1024 * 1024);
  }

  public StoredObject putTransactional(InputStream source) {
    if (!org.springframework.transaction.support.TransactionSynchronizationManager
        .isActualTransactionActive())
      throw new IllegalStateException("Object creation requires a transaction");
    var object = put(source);
    org.springframework.transaction.support.TransactionSynchronizationManager
        .registerSynchronization(
            new org.springframework.transaction.support.TransactionSynchronization() {
              @Override
              public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED) remove(object.key());
              }
            });
    return object;
  }

  public StoredObject put(InputStream source, long limit) {
    String key = UUID.randomUUID().toString().replace("-", "");
    Path temporary = root.resolve(key + ".part");
    try (source;
        var output = Files.newOutputStream(temporary)) {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[65536];
      long size = 0;
      int count;
      while ((count = source.read(buffer)) != -1) {
        size += count;
        if (size > limit) throw new ApiException(413, "上传内容超过本次允许的大小");
        output.write(buffer, 0, count);
        digest.update(buffer, 0, count);
      }
      if (size == 0) throw new ApiException(400, "文件不能为空");
      output.close();
      Files.move(temporary, path(key), StandardCopyOption.ATOMIC_MOVE);
      return new StoredObject(key, HexFormat.of().formatHex(digest.digest()), size);
    } catch (ApiException exception) {
      removeTemporary(temporary);
      throw exception;
    } catch (Exception exception) {
      removeTemporary(temporary);
      throw new ApiException(503, "文件存储暂不可用，请检查可用空间后重试");
    }
  }

  public Path path(String key) {
    if (key == null || !key.matches("[a-f0-9]{32}")) throw new ApiException(503, "文件存储标识无效");
    Path target = root.resolve(key).normalize();
    if (!target.getParent().equals(root)) throw new ApiException(503, "文件存储标识无效");
    return target;
  }

  /** Verifies with a bounded buffer, then rewinds the same open file for transfer. */
  public DownloadBody openVerified(String key, long expectedSize, String expectedHash) {
    DownloadBudget.beforeResponse();
    java.nio.channels.FileChannel channel = null;
    try {
      channel =
          java.nio.channels.FileChannel.open(
              path(key),
              java.nio.file.StandardOpenOption.READ,
              java.nio.file.LinkOption.NOFOLLOW_LINKS);
      var digest = DownloadBody.digest();
      var buffer = java.nio.ByteBuffer.allocate(65536);
      long size = 0;
      int count;
      while ((count = channel.read(buffer)) != -1) {
        DownloadBudget.beforeResponse();
        size += count;
        if (size > expectedSize) throw new ApiException(503, "原文件完整性校验失败，请联系管理员核查存储");
        buffer.flip();
        digest.update(buffer);
        buffer.clear();
      }
      DownloadBody.requireIntegrity(size, expectedSize, digest.digest(), expectedHash);
      DownloadBudget.beforeResponse();
      channel.position(0);
      return new DownloadBody(java.nio.channels.Channels.newInputStream(channel), size);
    } catch (Exception failure) {
      if (channel != null)
        try {
          channel.close();
        } catch (IOException ignored) {
        }
      if (failure instanceof ApiException api) throw api;
      throw new ApiException(503, "原文件暂不可用，请联系管理员核查存储");
    }
  }

  public byte[] read(String key) {
    try {
      return Files.readAllBytes(path(key));
    } catch (IOException exception) {
      throw new ApiException(503, "原文件暂不可用，请联系管理员核查存储");
    }
  }

  public void remove(String key) {
    try {
      Files.deleteIfExists(path(key));
    } catch (IOException exception) {
      throw new IllegalStateException("Uncommitted storage object requires cleanup", exception);
    }
  }

  /** Idempotent disposal of an explicitly queued, unreferenced object. Never follows links. */
  public static class UnverifiedObject extends RuntimeException {}

  public boolean removeVerified(String key, long size, String hash) {
    Path target = path(key);
    requireDisposalRoot();
    try {
      if (!Files.readAttributes(
              target,
              java.nio.file.attribute.BasicFileAttributes.class,
              java.nio.file.LinkOption.NOFOLLOW_LINKS)
          .isRegularFile()) throw new UnverifiedObject();
    } catch (java.nio.file.NoSuchFileException absent) {
      requireDisposalRoot();
      return false;
    } catch (IOException failure) {
      throw new ApiException(503, "原件状态无法核对，未执行清理");
    }
    try (var body = openVerified(key, size, hash)) {
      /* Validate the exact queued object first. */
    } catch (IOException | ApiException failure) {
      throw new UnverifiedObject();
    }
    try {
      boolean removed = Files.deleteIfExists(target);
      if (!removed) requireDisposalRoot();
      return removed;
    } catch (IOException e) {
      throw new ApiException(503, "原件清理暂不可用");
    }
  }

  private void requireDisposalRoot() {
    if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        || !Files.isReadable(root)) throw new ApiException(503, "原件存储目录不可用，未执行清理");
  }

  private void removeTemporary(Path temporary) {
    try {
      Files.deleteIfExists(temporary);
    } catch (IOException ignored) {
      /* The unique staging object is excluded from document access. */
    }
  }
}
