package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import cn.zhixu.knowledge.search.SearchIndexRepository;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** TC-030-03 background contention supplement; executed separately on the isolated MySQL schema. */
class RecycleAcceptanceTest extends RetentionHoldTest {
  org.springframework.mock.web.MockHttpSession auditSession() {
    var session = new org.springframework.mock.web.MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    return session;
  }

  @Autowired SearchIndexRepository index;

  @Test
  void tc03003QueuedIndexRebuildCannotReviveDeletedDocument() throws Exception {
    assertTrue(
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
                Integer.class,
                document)
            > 0);
    long version = version();
    var entered = new CountDownLatch(1);
    var tx = new TransactionTemplate(manager);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> delayed =
          tx.execute(
              status -> {
                jdbc.queryForObject(
                    "SELECT id FROM knowledge_library WHERE id=? FOR UPDATE", Long.class, library);
                var job =
                    pool.submit(
                        () -> {
                          entered.countDown();
                          index.rebuild(document);
                        });
                try {
                  assertTrue(entered.await(3, TimeUnit.SECONDS));
                  // The same library lock must hold the already submitted rebuild behind this
                  // deletion.
                  assertThrows(TimeoutException.class, () -> job.get(250, TimeUnit.MILLISECONDS));
                  mvc.perform(
                          delete("/api/documents/" + document)
                              .param("version", String.valueOf(version))
                              .with(user(owner))
                              .session(auditSession())
                              .with(csrf()))
                      .andExpect(status().isOk());
                  assertEquals(
                      0,
                      jdbc.queryForObject(
                          "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
                          Integer.class,
                          document));
                } catch (Exception e) {
                  throw new RuntimeException(e);
                }
                return job;
              });
      delayed.get(10, TimeUnit.SECONDS);
      for (int n = 0; n < 20; n++) {
        // Re-run real application index code after the queued job, including a full-library
        // rebuild.
        if (n % 2 == 0) index.rebuild(document);
        else index.rebuildLibrary(library);
        mvc.perform(
                get("/api/search/fulltext")
                    .param("libraryId", String.valueOf(library))
                    .param("q", "金额")
                    .param("mode", "exact")
                    .with(user(reader))
                    .session(auditSession()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/documents/" + document).with(user(reader)).session(auditSession()))
            .andExpect(status().isNotFound());
        assertEquals(
            0,
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_search_chunk WHERE document_id=?",
                Integer.class,
                document));
        assertNotNull(
            jdbc.queryForObject(
                "SELECT deleted_at FROM knowledge_document WHERE id=?",
                java.sql.Timestamp.class,
                document));
      }
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_RECYCLED' AND resource_id=?",
              Integer.class,
              String.valueOf(document)));
    }
  }
}
