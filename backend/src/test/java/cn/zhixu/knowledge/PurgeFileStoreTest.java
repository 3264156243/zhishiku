package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.storage.LocalObjectStore;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PurgeFileStoreTest {
  @TempDir Path temporary;

  @Test
  void unavailableRootIsNotMistakenForAnAlreadyDeletedObject() throws Exception {
    Path root = temporary.resolve("managed"), offline = temporary.resolve("offline");
    assertTrue(
        root.toAbsolutePath().normalize().startsWith(temporary.toAbsolutePath().normalize()));
    assertTrue(
        offline.toAbsolutePath().normalize().startsWith(temporary.toAbsolutePath().normalize()));
    var store = new LocalObjectStore(root.toString());
    var object = store.put(new ByteArrayInputStream(new byte[] {1, 2, 3}));
    Files.move(root, offline);
    assertEquals(
        503,
        assertThrows(
                ApiException.class,
                () -> store.removeVerified(object.key(), object.size(), object.sha256()))
            .status);
    assertTrue(Files.exists(offline.resolve(object.key())));
  }

  @Test
  void absentObjectWithAnAvailableRootIsAnIdempotentCompletion() throws Exception {
    var store = new LocalObjectStore(temporary.resolve("managed").toString());
    var object = store.put(new ByteArrayInputStream(new byte[] {1, 2, 3}));
    assertTrue(store.removeVerified(object.key(), object.size(), object.sha256()));
    assertFalse(store.removeVerified(object.key(), object.size(), object.sha256()));
  }
}
