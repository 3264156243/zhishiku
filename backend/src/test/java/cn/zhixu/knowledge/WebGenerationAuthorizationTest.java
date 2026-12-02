package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.conversation.ConversationService;
import cn.zhixu.knowledge.conversation.MockAnswerModel;
import cn.zhixu.knowledge.identity.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class WebGenerationAuthorizationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired ConversationService conversations;
  @Autowired AccountService accounts;
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper mapper;
  @Autowired PasswordEncoder encoder;
  @Autowired cn.zhixu.knowledge.conversation.GenerationAttemptService attempts;
  @Autowired cn.zhixu.knowledge.conversation.WebConversationService web;
  @MockitoSpyBean cn.zhixu.knowledge.audit.AuditService audit;
  @MockitoSpyBean MockAnswerModel model;
  @MockitoSpyBean Clock clock;
  @MockitoSpyBean cn.zhixu.knowledge.model.SiliconFlowEmbedding embeddings;
  @MockitoSpyBean cn.zhixu.knowledge.model.ModelConfigurationService configurations;
  @Autowired cn.zhixu.knowledge.search.HybridAnswerRetrieval hybrid;

  float[] unitQuery() {
    var vector = new float[cn.zhixu.knowledge.model.SiliconFlowEmbedding.DIMENSIONS];
    vector[0] = 1;
    return vector;
  }

  void enableQueryVector() {
    doReturn(List.of(library)).when(embeddings).libraries();
    content.member(owner, library, accounts.require(admin).id(), "READER");
    doAnswer(call -> call.<List<String>>getArgument(0).stream().map(text -> unitQuery()).toList())
        .when(embeddings)
        .embed(org.mockito.ArgumentMatchers.anyList());
    hybrid.index(admin, document, null);
    org.mockito.Mockito.clearInvocations(embeddings);
  }

  void queryVector(java.util.function.Supplier<float[]> call) {
    doAnswer(
            invocation -> {
              assertEquals(List.of("身份"), invocation.getArgument(0));
              assertFalse(
                  TransactionSynchronizationManager.isActualTransactionActive(),
                  "query vector must not hold a business transaction");
              return List.of(call.get());
            })
        .when(embeddings)
        .embed(org.mockito.ArgumentMatchers.anyList());
  }

  @Test
  void webQueryVectorRunsOutsideTransactionAndReplaySkipsProvider() throws Exception {
    enableQueryVector();
    queryVector(this::unitQuery);
    assertEquals(200, ask(session()).getResponse().getStatus());
    var turn = conversations.detail(owner, conversation).turns().getFirst();
    assertEquals("authorized-hybrid-v1", turn.strategy());
    assertEquals(document, turn.evidence().getFirst().documentId());
    assertEquals(200, ask(session()).getResponse().getStatus());
    org.mockito.Mockito.verify(embeddings, org.mockito.Mockito.times(1)).embed(List.of("身份"));
    assertEquals(1, turns());
  }

  @Test
  void libraryMutationAndForceLogoutCompleteWhileVectorProviderIsBlocked() throws Exception {
    enableQueryVector();
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    queryVector(
        () -> {
          entered.countDown();
          try {
            assertTrue(release.await(10, TimeUnit.SECONDS));
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          return unitQuery();
        });
    try (var pool = Executors.newFixedThreadPool(2)) {
      var pending = pool.submit(() -> ask(session()));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        pool.submit(() -> content.member(owner, library, accounts.require(reviewer).id(), "EDITOR"))
            .get(2, TimeUnit.SECONDS);
        pool.submit(() -> accounts.forceLogout(admin, ownerId)).get(2, TimeUnit.SECONDS);
      } finally {
        release.countDown();
      }
      assertEquals(401, pending.get(5, TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(0, turns());
      org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
    }
  }

  @Test
  void stopDuringVectorWaitDoesNotFallBackOrCallAnswerModel() throws Exception {
    enableQueryVector();
    var entered = new CountDownLatch(1);
    queryVector(
        () -> {
          entered.countDown();
          while (true) {
            cn.zhixu.knowledge.conversation.GenerationControl.check();
            try {
              Thread.sleep(20);
            } catch (InterruptedException e) {
              throw new IllegalStateException(e);
            }
          }
        });
    try (var pool = Executors.newSingleThreadExecutor()) {
      var pending = pool.submit(() -> streamAsk(session()));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      attempts.cancel(owner, conversation, key);
      String events = pending.get(5, TimeUnit.SECONDS).getResponse().getContentAsString();
      assertTrue(events.contains("409"));
      assertFalse(events.contains("event: answer"));
      assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
      assertEquals(0, turns());
      assertEquals(
          0,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM model_call WHERE conversation_id=?",
              Integer.class,
              conversation));
      org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
    }
  }

  @Test
  void vectorUnavailableFallsBackToFreshAuthorizedKeywordResults() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          throw new cn.zhixu.knowledge.model.SiliconFlowEmbedding.Unavailable();
        });
    assertEquals(200, ask(session()).getResponse().getStatus());
    var turn = conversations.detail(owner, conversation).turns().getFirst();
    assertEquals("authorized-keyword-v1", turn.strategy());
    assertEquals(document, turn.evidence().getFirst().documentId());
  }

  @Test
  void identityFailureTakesPriorityOverVectorUnavailableFallback() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          accounts.forceLogout(admin, ownerId);
          throw new cn.zhixu.knowledge.model.SiliconFlowEmbedding.Unavailable();
        });
    assertEquals(401, ask(session()).getResponse().getStatus());
    assertEquals(0, turns());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @Test
  void changedConversationDuringVectorWaitRejectsBeforeLanguageModel() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          conversations.update(owner, conversation, 0, "已改名", "ACTIVE");
          return unitQuery();
        });
    assertEquals(409, ask(session()).getResponse().getStatus());
    assertEquals(0, turns());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @Test
  void removedIndexDuringVectorWaitIsNotUsedFromAnOldCandidateSnapshot() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          var index = hybrid.documentIndex(admin, document);
          hybrid.remove(
              admin,
              document,
              new cn.zhixu.knowledge.search.HybridAnswerRetrieval.IndexChange(
                  index.documentVersion(), index.buildId()));
          return unitQuery();
        });
    assertEquals(200, ask(session()).getResponse().getStatus());
    var turn = conversations.detail(owner, conversation).turns().getFirst();
    assertEquals("authorized-keyword-v1", turn.strategy());
    assertEquals(document, turn.evidence().getFirst().documentId());
  }

  @Test
  void narrowedDocumentAclDuringVectorWaitHidesBothSemanticAndKeywordMatches() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          jdbc.update(
              "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?",
              document);
          jdbc.update(
              "INSERT INTO document_acl(document_id,user_id) VALUES (?,?)",
              document,
              accounts.require(reviewer).id());
          return unitQuery();
        });
    assertEquals(200, ask(session()).getResponse().getStatus());
    assertTrue(conversations.detail(owner, conversation).turns().getFirst().evidence().isEmpty());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @Test
  void changedExternalApprovalDuringVectorWaitRejectsReturnedVector() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          doReturn(List.of()).when(embeddings).libraries();
          return unitQuery();
        });
    assertEquals(409, ask(session()).getResponse().getStatus());
    assertEquals(0, turns());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @Test
  void unindexedLibraryDoesNotSendQuestionToVectorProvider() throws Exception {
    doReturn(List.of(library)).when(embeddings).libraries();
    assertEquals(200, ask(session()).getResponse().getStatus());
    org.mockito.Mockito.verify(embeddings, org.mockito.Mockito.never())
        .embed(org.mockito.ArgumentMatchers.anyList());
  }

  @Test
  void scopeRevocationInterruptsCooperatingVectorWaitWithoutCallingLanguageModel()
      throws Exception {
    enableQueryVector();
    conversation = conversations.createScoped(reviewer, List.of(library), "成员向量等待").id();
    var entered = new CountDownLatch(1);
    queryVector(
        () -> {
          entered.countDown();
          while (true) {
            cn.zhixu.knowledge.conversation.GenerationControl.check();
            try {
              Thread.sleep(20);
            } catch (InterruptedException e) {
              throw new IllegalStateException(e);
            }
          }
        });
    var request = new org.springframework.mock.web.MockHttpServletRequest();
    var session = session();
    session.setAttribute("accountName", reviewer);
    request.setSession(session);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var pending =
          pool.submit(() -> web.send(reviewer, conversation, 0, key, "身份", null, request));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      pool.submit(() -> content.revoke(owner, library, accounts.require(reviewer).id()))
          .get(2, TimeUnit.SECONDS);
      var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
      assertInstanceOf(cn.zhixu.knowledge.common.ApiException.class, failure.getCause());
      assertEquals(404, ((cn.zhixu.knowledge.common.ApiException) failure.getCause()).status);
      assertEquals(0, turns());
      assertEquals("REJECTED", attempts.history(reviewer, conversation).getFirst().state());
      org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
    }
  }

  @Test
  void stopTakesPriorityWhenVectorProviderAlsoFails() throws Exception {
    enableQueryVector();
    queryVector(
        () -> {
          attempts.cancel(owner, conversation, key);
          throw new cn.zhixu.knowledge.model.SiliconFlowEmbedding.Unavailable();
        });
    assertEquals(409, ask(session()).getResponse().getStatus());
    assertEquals(0, turns());
    assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @Test
  void changedRetrievalConfigurationDuringVectorWaitRejectsBeforeAnswerModel() throws Exception {
    enableQueryVector();
    var current = configurations.snapshot(owner);
    queryVector(
        () -> {
          doReturn(
                  new cn.zhixu.knowledge.model.ModelConfigurationService.Snapshot(
                      current.source(),
                      current.revision(),
                      current.parameters(),
                      current.fingerprint() + "-changed"))
              .when(configurations)
              .snapshot(owner);
          return unitQuery();
        });
    assertEquals(409, ask(session()).getResponse().getStatus());
    assertEquals(0, turns());
    org.mockito.Mockito.verify(model, org.mockito.Mockito.never()).answer();
  }

  @LocalServerPort int port;

  @Test
  void changingHistoricalSourceWhileModelWaitsRejectsEvenWithUnchangedCurrentEvidence()
      throws Exception {
    long current =
        content.upload(owner, library, "住宿标准.txt", "住宿标准独立资料".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, current, 0, "submit");
    content.transition(reviewer, current, 1, "approve");
    conversations.send(owner, conversation, 0, UUID.randomUUID().toString(), "身份");
    var entered = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              while (true) {
                cn.zhixu.knowledge.conversation.GenerationControl.check();
                Thread.sleep(20);
              }
            })
        .when(model)
        .answer();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var request = new org.springframework.mock.web.MockHttpServletRequest();
      request.setSession(session());
      var pending = pool.submit(() -> web.send(owner, conversation, 1, key, "住宿", null, request));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      jdbc.update("UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
      var failure = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
      assertInstanceOf(cn.zhixu.knowledge.common.ApiException.class, failure.getCause());
      assertEquals(409, ((cn.zhixu.knowledge.common.ApiException) failure.getCause()).status);
      assertEquals(1, turns());
      assertEquals(
          2L,
          jdbc.queryForObject(
                  "SELECT version FROM knowledge_document WHERE id=?", Long.class, current)
              .longValue());
    }
  }

  String owner, reviewer, admin;
  long library, document, conversation, ownerId;
  String key;
  static final String MARKER = "模型迟到结果不可泄露";
  @Autowired cn.zhixu.knowledge.web.ConversationStreamController streaming;

  MvcResult streamAsk(MockHttpSession session) throws Exception {
    return mvc.perform(
            post("/api/conversations/" + conversation + "/turns/stream")
                .contentType("application/json")
                .accept("text/event-stream", "application/json")
                .content(body())
                .with(user(owner))
                .with(csrf())
                .session(session))
        .andReturn();
  }

  String directStream(
      org.springframework.mock.web.MockHttpServletResponse response, MockHttpSession session)
      throws Exception {
    var request = new org.springframework.mock.web.MockHttpServletRequest();
    request.setSession(session);
    streaming.send(
        () -> owner,
        conversation,
        new cn.zhixu.knowledge.web.ConversationController.Send(0, key, "身份"),
        request,
        response);
    return response.getContentAsString(StandardCharsets.UTF_8);
  }

  org.springframework.mock.web.MockHttpServletResponse onFrame(
      java.util.function.Consumer<String> hook) {
    return new org.springframework.mock.web.MockHttpServletResponse() {
      @Override
      public jakarta.servlet.ServletOutputStream getOutputStream() {
        var target = super.getOutputStream();
        return new jakarta.servlet.ServletOutputStream() {
          public boolean isReady() {
            return true;
          }

          public void setWriteListener(jakarta.servlet.WriteListener listener) {}

          public void write(int value) throws java.io.IOException {
            target.write(value);
          }

          public void write(byte[] bytes, int offset, int size) throws java.io.IOException {
            target.write(bytes, offset, size);
            hook.accept(new String(bytes, offset, size, StandardCharsets.UTF_8));
          }

          public void flush() throws java.io.IOException {
            target.flush();
          }
        };
      }
    };
  }

  @Test
  void streamCompletesOnlyWithSavedValidatedAnswerAndReplayDoesNotCallModelTwice()
      throws Exception {
    var calls = new AtomicInteger();
    doAnswer(
            call -> {
              calls.incrementAndGet();
              return "已校验😀".repeat(120);
            })
        .when(model)
        .answer();
    var first = streamAsk(session()).getResponse();
    String events = first.getContentAsString(StandardCharsets.UTF_8);
    assertEquals(200, first.getStatus());
    assertEquals("no-store", first.getHeader("Cache-Control"));
    assertEquals("no", first.getHeader("X-Accel-Buffering"));
    assertTrue(events.startsWith("event: progress"));
    assertTrue(events.contains("event: done"));
    assertTrue(events.split("event: answer", -1).length > 2);
    assertEquals(1, turns());
    assertTrue(streamAsk(session()).getResponse().getContentAsString().contains("event: done"));
    assertEquals(1, calls.get());
  }

  @Test
  void streamRequiresCsrfAndDoesNotExposeForeignConversationBeforeHeaders() throws Exception {
    var noCsrf =
        mvc.perform(
                post("/api/conversations/" + conversation + "/turns/stream")
                    .contentType("application/json")
                    .content(body())
                    .with(user(owner))
                    .session(session()))
            .andReturn();
    assertEquals(403, noCsrf.getResponse().getStatus());
    var foreign = session();
    foreign.setAttribute("accountName", admin);
    var denied =
        mvc.perform(
                post("/api/conversations/" + conversation + "/turns/stream")
                    .contentType("application/json")
                    .accept("text/event-stream", "application/json")
                    .content(body())
                    .with(user(admin))
                    .with(csrf())
                    .session(foreign))
            .andReturn();
    assertEquals(404, denied.getResponse().getStatus());
    assertFalse(denied.getResponse().getContentAsString().contains("event: answer"));
    assertEquals(0, turns());
  }

  @Test
  void failedModelProducesErrorEventWithoutAnswerOrDone() throws Exception {
    org.mockito.Mockito.doThrow(new cn.zhixu.knowledge.conversation.AnswerModel.Failure(null))
        .when(model)
        .answer();
    String events = streamAsk(session()).getResponse().getContentAsString();
    assertTrue(events.contains("event: error"));
    assertTrue(events.contains("502"));
    assertFalse(events.contains("event: answer"));
    assertFalse(events.contains("event: done"));
    assertEquals(0, turns());
  }

  @Test
  void sourceVersionChangeAfterFirstFrameBlocksRemainingFramesAndCompletion() throws Exception {
    doReturn("合成😀".repeat(400)).when(model).answer();
    var frames = new AtomicInteger();
    String events =
        directStream(
            onFrame(
                frame -> {
                  if (frame.startsWith("event: answer") && frames.incrementAndGet() == 1)
                    jdbc.update(
                        "UPDATE knowledge_document SET version=version+1 WHERE id=?", document);
                }),
            session());
    assertEquals(1, frames.get());
    assertTrue(events.contains("event: error"));
    assertFalse(events.contains("event: done"));
    assertEquals(1, turns());
    assertEquals("SUCCEEDED", attempts.history(owner, conversation).getFirst().state());
  }

  @Test
  void forceLogoutAfterFirstFrameSuppressesRemainingAnswerAndSendsOnlyFixedError()
      throws Exception {
    doReturn("合成😀".repeat(400)).when(model).answer();
    var frames = new AtomicInteger();
    String events =
        directStream(
            onFrame(
                frame -> {
                  if (frame.startsWith("event: answer") && frames.incrementAndGet() == 1)
                    accounts.forceLogout(admin, ownerId);
                }),
            session());
    assertEquals(1, frames.get());
    assertTrue(events.contains("\"status\":401"));
    assertFalse(events.contains("event: done"));
    assertEquals(1, turns());
  }

  @Test
  void streamStopDuringGenerationHasNoAnswerAndKeepsFailedCallLedger() throws Exception {
    var entered = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              while (true) {
                cn.zhixu.knowledge.conversation.GenerationControl.check();
                Thread.sleep(20);
              }
            })
        .when(model)
        .answer();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var pending = pool.submit(() -> streamAsk(session()));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      attempts.cancel(owner, conversation, key);
      String events = pending.get(5, TimeUnit.SECONDS).getResponse().getContentAsString();
      assertTrue(events.contains("event: error"));
      assertTrue(events.contains("409"));
      assertFalse(events.contains("event: answer"));
      assertFalse(events.contains("event: done"));
      assertEquals(0, turns());
      assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
    }
  }

  @Test
  void disconnectedWriterDuringPreparationCancelsBeforeModelAndReleasesAdmission()
      throws Exception {
    var response =
        new org.springframework.mock.web.MockHttpServletResponse() {
          int writes;

          @Override
          public jakarta.servlet.ServletOutputStream getOutputStream() {
            var target = super.getOutputStream();
            return new jakarta.servlet.ServletOutputStream() {
              public boolean isReady() {
                return true;
              }

              public void setWriteListener(jakarta.servlet.WriteListener listener) {}

              public void write(int value) throws java.io.IOException {
                target.write(value);
              }

              public void write(byte[] bytes, int offset, int size) throws java.io.IOException {
                if (new String(bytes, offset, size, StandardCharsets.UTF_8).contains("GENERATING"))
                  throw new java.io.IOException("synthetic disconnect");
                writes++;
                target.write(bytes, offset, size);
              }
            };
          }
        };
    directStream(response, session());
    assertEquals(0, turns());
    assertEquals("FAILED", attempts.history(owner, conversation).getFirst().state());
    assertEquals("CONNECTION_CLOSED", attempts.history(owner, conversation).getFirst().reason());
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=?",
            Integer.class,
            conversation));
    key = UUID.randomUUID().toString();
    assertTrue(streamAsk(session()).getResponse().getContentAsString().contains("event: done"));
    assertFalse(cn.zhixu.knowledge.conversation.GenerationDelivery.streaming());
  }

  @BeforeEach
  void setup() throws Exception {
    try (var connection = jdbc.getDataSource().getConnection()) {
      String url = connection.getMetaData().getURL();
      assertTrue(
          url.startsWith("jdbc:h2:mem:")
              || url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"));
    }
    var suffix = UUID.randomUUID().toString().substring(0, 8);
    owner = "webgen_owner_" + suffix;
    reviewer = "webgen_review_" + suffix;
    admin = "webgen_admin_" + suffix;
    for (var actor : List.of(owner, reviewer, admin))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,?)",
          actor,
          actor,
          actor.equals(admin) ? "ADMIN" : "USER");
    ownerId = accounts.require(owner).id();
    library = content.createLibrary(owner, "身份校验库", "");
    content.member(owner, library, accounts.require(reviewer).id(), "REVIEWER");
    document =
        content.upload(owner, library, "身份校验制度.txt", "身份校验制度内容".getBytes(StandardCharsets.UTF_8));
    content.transition(owner, document, 0, "submit");
    content.transition(reviewer, document, 1, "approve");
    conversation = conversations.create(owner, library, "等待中的问答").id();
    key = UUID.randomUUID().toString();
  }

  record StreamClient(HttpClient client, String base, String header, String token) {}

  StreamClient streamClient() throws Exception {
    String password = "test-stream-" + UUID.randomUUID();
    jdbc.update(
        "UPDATE app_user SET password_hash=? WHERE id=?", encoder.encode(password), ownerId);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    String base = "http://127.0.0.1:" + port;
    var csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    var login =
        client.send(
            HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(owner, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, login.statusCode());
    csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    return new StreamClient(
        client, base, csrf.get("headerName").asText(), csrf.get("token").asText());
  }

  HttpRequest wireRequest(StreamClient client) throws Exception {
    return HttpRequest.newBuilder(
            URI.create(client.base() + "/api/conversations/" + conversation + "/turns/stream"))
        .header(client.header(), client.token())
        .header("Content-Type", "application/json")
        .header("Accept", "text/event-stream, application/json")
        .POST(HttpRequest.BodyPublishers.ofByteArray(body()))
        .build();
  }

  @Test
  void realHttpProgressArrivesWhileModelIsBlockedAndStopEndsStreamWithoutAnAnswer()
      throws Exception {
    var client = streamClient();
    var entered = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
              while (System.nanoTime() < until) {
                cn.zhixu.knowledge.conversation.GenerationControl.check();
                Thread.sleep(20);
              }
              throw new IllegalStateException("stop missing");
            })
        .when(model)
        .answer();
    var wire =
        client
            .client()
            .sendAsync(wireRequest(client), HttpResponse.BodyHandlers.ofInputStream())
            .get(5, TimeUnit.SECONDS);
    assertEquals(200, wire.statusCode());
    try (var input =
            new java.io.BufferedReader(
                new java.io.InputStreamReader(wire.body(), StandardCharsets.UTF_8));
        var pool = Executors.newSingleThreadExecutor()) {
      assertEquals("event: progress", pool.submit(input::readLine).get(2, TimeUnit.SECONDS));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      assertEquals(0, turns());
      attempts.cancel(owner, conversation, key);
      String rest =
          pool.submit(() -> input.lines().collect(java.util.stream.Collectors.joining("\n")))
              .get(5, TimeUnit.SECONDS);
      assertTrue(rest.contains("event: error"));
      assertTrue(rest.contains("409"));
      assertFalse(rest.contains("event: answer"));
      assertFalse(rest.contains("event: done"));
    }
    assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
    assertEquals(0, turns());
  }

  @Test
  void realHttpDisconnectEndsCooperatingModelAndDoesNotSaveAnswer() throws Exception {
    var client = streamClient();
    var entered = new CountDownLatch(1);
    var exited = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              try {
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (System.nanoTime() < until) {
                  cn.zhixu.knowledge.conversation.GenerationControl.check();
                  Thread.sleep(20);
                }
                throw new IllegalStateException("disconnect missing");
              } finally {
                exited.countDown();
              }
            })
        .when(model)
        .answer();
    var wire =
        client
            .client()
            .sendAsync(wireRequest(client), HttpResponse.BodyHandlers.ofInputStream())
            .get(5, TimeUnit.SECONDS);
    assertTrue(entered.await(5, TimeUnit.SECONDS));
    wire.body().close();
    assertTrue(exited.await(6, TimeUnit.SECONDS));
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
    while (attempts.history(owner, conversation).getFirst().state().equals("GENERATING")
        && System.nanoTime() < until) Thread.sleep(20);
    assertEquals(0, turns());
    assertEquals("FAILED", attempts.history(owner, conversation).getFirst().state());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=? AND state='FAILED'",
            Integer.class,
            conversation));
  }

  @Test
  void accountStreamLimitRejectsSecondConnectionWithoutStartingAnotherAttempt() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              assertTrue(release.await(10, TimeUnit.SECONDS));
              return MARKER;
            })
        .when(model)
        .answer();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var first = pool.submit(() -> streamAsk(session()));
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(429, streamAsk(session()).getResponse().getStatus());
      } finally {
        release.countDown();
      }
      assertTrue(
          first
              .get(5, TimeUnit.SECONDS)
              .getResponse()
              .getContentAsString()
              .contains("event: done"));
      assertEquals(1, attempts.history(owner, conversation).size());
      assertEquals(1, turns());
    }
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM model_call WHERE user_id=?", ownerId);
    jdbc.update("DELETE FROM model_account_quota WHERE user_id=?", ownerId);
    jdbc.update("DELETE FROM knowledge_conversation WHERE library_id=?", library);
    for (String table :
        List.of(
            "document_metadata_history",
            "governance_todo_acknowledgement",
            "document_metadata",
            "document_search_chunk",
            "document_tag",
            "document_text_chunk",
            "revision_text_chunk",
            "document_revision",
            "document_acl",
            "document_task"))
      jdbc.update(
          "DELETE FROM "
              + table
              + " WHERE document_id IN (SELECT id FROM knowledge_document WHERE library_id=?)",
          library);
    jdbc.update("DELETE FROM knowledge_document WHERE library_id=?", library);
    jdbc.update("DELETE FROM library_member WHERE library_id=?", library);
    jdbc.update("DELETE FROM knowledge_library WHERE id=?", library);
    for (String actor : List.of(owner, reviewer, admin)) {
      jdbc.update("DELETE FROM audit_event WHERE actor=?", actor);
      jdbc.update("DELETE FROM app_user WHERE username=?", actor);
    }
  }

  MockHttpSession session() {
    var session = new MockHttpSession();
    session.setAttribute("accountVersion", 0L);
    session.setAttribute("accountName", owner);
    session.setMaxInactiveInterval(1800);
    return session;
  }

  byte[] body() throws Exception {
    return mapper.writeValueAsBytes(Map.of("version", 0, "requestId", key, "question", "身份"));
  }

  MvcResult ask(MockHttpSession session) throws Exception {
    return mvc.perform(
            post("/api/conversations/" + conversation + "/turns")
                .contentType("application/json")
                .content(body())
                .with(user(owner))
                .with(csrf())
                .session(session))
        .andReturn();
  }

  long turns() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM conversation_turn WHERE conversation_id=?", Long.class, conversation);
  }

  void rejected(MvcResult response, int status) throws Exception {
    assertEquals(status, response.getResponse().getStatus());
    assertFalse(response.getResponse().getContentAsString(StandardCharsets.UTF_8).contains(MARKER));
    assertEquals(0, turns());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=? AND state='SUCCEEDED'",
            Integer.class,
            conversation));
  }

  @Test
  void logoutWhileGeneratingDiscardsResponseAndTurnButKeepsActualCallRecord() throws Exception {
    var session = session();
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              session.invalidate();
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session), 401);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE actor=? AND"
                + " action='WEB_GENERATION_RESULT_DISCARDED'",
            Integer.class,
            owner));
  }

  @Test
  void modelFailureAfterLogoutStillReturnsIdentityFailure() throws Exception {
    var session = session();
    doAnswer(
            call -> {
              session.invalidate();
              throw new cn.zhixu.knowledge.conversation.AnswerModel.Failure(null);
            })
        .when(model)
        .answer();
    var response = ask(session);
    assertEquals(401, response.getResponse().getStatus());
    assertEquals(0, turns());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM model_call WHERE conversation_id=? AND state='FAILED'",
            Integer.class,
            conversation));
  }

  @Test
  void forceLogoutDuringModelCallIsCommittedIndependently() throws Exception {
    doAnswer(
            call -> {
              accounts.forceLogout(admin, ownerId);
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session()), 401);
    assertEquals(
        1L,
        jdbc.queryForObject("SELECT auth_version FROM app_user WHERE id=?", Long.class, ownerId));
  }

  @Test
  void disabledAccountCannotPublishLateModelResult() throws Exception {
    doAnswer(
            call -> {
              accounts.enabled(admin, ownerId, false);
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session()), 401);
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM app_user WHERE id=? AND enabled=TRUE", Integer.class, ownerId));
  }

  @Test
  void changedSessionIdentityCannotReviveAnOldRequest() throws Exception {
    var session = session();
    doAnswer(
            call -> {
              session.setAttribute("accountName", reviewer);
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session), 401);
  }

  @Test
  void exactThirtyMinuteIdleBoundaryRejectsTheLateResult() throws Exception {
    var session = session();
    doAnswer(
            call -> {
              doReturn(Instant.ofEpochMilli(session.getLastAccessedTime() + 1800000L))
                  .when(clock)
                  .instant();
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session), 401);
  }

  @Test
  void beforeIdleBoundaryStillAllowsAuthorizedResultAndReplay() throws Exception {
    var session = session();
    var calls = new AtomicInteger();
    doAnswer(
            call -> {
              calls.incrementAndGet();
              var request = new org.springframework.mock.web.MockHttpServletRequest();
              request.setSession(session);
              var boundaryClock =
                  Clock.fixed(
                      Instant.ofEpochMilli(session.getLastAccessedTime() + 1799999L),
                      ZoneOffset.UTC);
              new cn.zhixu.knowledge.security.WebGenerationAuthorization(
                      request, owner, accounts, boundaryClock)
                  .verify();
              return MARKER;
            })
        .when(model)
        .answer();
    assertEquals(200, ask(session).getResponse().getStatus());
    assertEquals(1, turns());
    assertEquals(200, ask(session).getResponse().getStatus());
    assertEquals(1, calls.get());
    assertEquals(1, turns());
  }

  @Test
  void documentRevocationWhileGeneratingRejectsWithoutSavingAnAnswer() throws Exception {
    doAnswer(
            call -> {
              jdbc.update(
                  "UPDATE knowledge_document SET restricted=TRUE,version=version+1 WHERE id=?",
                  document);
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session()), 404);
  }

  @Test
  void conversationConflictDoesNotOverwriteOrSaveTheOldGeneration() throws Exception {
    doAnswer(
            call -> {
              jdbc.update(
                  "UPDATE knowledge_conversation SET version=version+1 WHERE id=?", conversation);
              return MARKER;
            })
        .when(model)
        .answer();
    rejected(ask(session()), 409);
  }

  @Test
  void successAuditFailureRollsBackAnswerAndFinalStateTogether() {
    var request = new org.springframework.mock.web.MockHttpServletRequest();
    request.setSession(session());
    org.mockito.Mockito.doThrow(
            new IllegalStateException("simulated generation success audit failure"))
        .when(audit)
        .record(
            org.mockito.ArgumentMatchers.eq(owner),
            org.mockito.ArgumentMatchers.eq("GENERATION_SUCCEEDED"),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any());
    assertThrows(
        IllegalStateException.class,
        () -> web.send(owner, conversation, 0, key, "身份", null, request));
    assertEquals(0, turns());
    assertEquals("FAILED", attempts.history(owner, conversation).getFirst().state());
  }

  @Test
  void cancellationStopsCooperatingModelAndAllowsANewAttempt() throws Exception {
    var entered = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              while (true) {
                cn.zhixu.knowledge.conversation.GenerationControl.check();
                Thread.sleep(20);
              }
            })
        .when(model)
        .answer();
    try (var pool = Executors.newSingleThreadExecutor()) {
      var result = pool.submit(() -> ask(session()));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      attempts.cancel(owner, conversation, key);
      assertEquals(409, result.get(5, TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals(0, turns());
      assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM model_call WHERE conversation_id=? AND state='FAILED'",
              Integer.class,
              conversation));
      key = UUID.randomUUID().toString();
      doReturn(MARKER).when(model).answer();
      assertEquals(200, ask(session()).getResponse().getStatus());
      assertEquals(1, turns());
      assertEquals("SUCCEEDED", attempts.history(owner, conversation).getFirst().state());
    }
  }

  @Test
  void cancellationAfterCommitCannotClaimTheAnswerWasStopped() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              assertTrue(release.await(10, TimeUnit.SECONDS));
              return call.callRealMethod();
            })
        .when(audit)
        .record(
            org.mockito.ArgumentMatchers.eq(owner),
            org.mockito.ArgumentMatchers.eq("CONVERSATION_TURN_CREATED"),
            org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.any());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var result = pool.submit(() -> ask(session()));
      assertTrue(entered.await(5, TimeUnit.SECONDS));
      var stop = pool.submit(() -> attempts.cancel(owner, conversation, key));
      try {
        Thread.sleep(100);
        assertFalse(stop.isDone());
      } finally {
        release.countDown();
      }
      assertEquals(200, result.get(5, TimeUnit.SECONDS).getResponse().getStatus());
      assertEquals("SUCCEEDED", stop.get(5, TimeUnit.SECONDS).state());
      assertEquals(1, turns());
    }
  }

  @Test
  void realHttpStopCancelsTheCooperatingGenerationWithoutSavingAnAnswer() throws Exception {
    String password = "test-generation-" + UUID.randomUUID();
    jdbc.update(
        "UPDATE app_user SET password_hash=? WHERE id=?", encoder.encode(password), ownerId);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();
    String base = "http://127.0.0.1:" + port;
    var csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    assertEquals(
        200,
        client
            .send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                    .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(
                        HttpRequest.BodyPublishers.ofString(
                            "username="
                                + URLEncoder.encode(owner, StandardCharsets.UTF_8)
                                + "&password="
                                + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                    .build(),
                HttpResponse.BodyHandlers.ofString())
            .statusCode());
    csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    var entered = new CountDownLatch(1);
    doAnswer(
            call -> {
              entered.countDown();
              long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
              while (System.nanoTime() < until) {
                cn.zhixu.knowledge.conversation.GenerationControl.check();
                Thread.sleep(20);
              }
              throw new IllegalStateException("Cancellation did not arrive");
            })
        .when(model)
        .answer();
    var future =
        client.sendAsync(
            HttpRequest.newBuilder(
                    URI.create(base + "/api/conversations/" + conversation + "/turns"))
                .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertTrue(entered.await(5, TimeUnit.SECONDS));
    var stop =
        client.send(
            HttpRequest.newBuilder(
                    URI.create(
                        base
                            + "/api/conversations/"
                            + conversation
                            + "/generations/"
                            + key
                            + "/cancel"))
                .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, stop.statusCode());
    assertEquals(409, future.get(5, TimeUnit.SECONDS).statusCode());
    assertEquals(0, turns());
    assertEquals("CANCELLED", attempts.history(owner, conversation).getFirst().state());
  }

  @Test
  void realHttpForceLogoutCompletesBeforeBlockedModelAndOldResponseIsDenied() throws Exception {
    String password = "test-webgen-" + UUID.randomUUID();
    jdbc.update(
        "UPDATE app_user SET password_hash=? WHERE id=?", encoder.encode(password), ownerId);
    var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    var client =
        HttpClient.newBuilder()
            .cookieHandler(cookies)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    String base = "http://127.0.0.1:" + port;
    var csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    var login =
        client.send(
            HttpRequest.newBuilder(URI.create(base + "/api/auth/login"))
                .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "username="
                            + URLEncoder.encode(owner, StandardCharsets.UTF_8)
                            + "&password="
                            + URLEncoder.encode(password, StandardCharsets.UTF_8)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, login.statusCode());
    csrf =
        mapper.readTree(
            client
                .send(
                    HttpRequest.newBuilder(URI.create(base + "/api/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString())
                .body());
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
              entered.countDown();
              assertTrue(release.await(10, TimeUnit.SECONDS));
              return MARKER;
            })
        .when(model)
        .answer();
    var future =
        client.sendAsync(
            HttpRequest.newBuilder(
                    URI.create(base + "/api/conversations/" + conversation + "/turns"))
                .header(csrf.get("headerName").asText(), csrf.get("token").asText())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    try (var executor = Executors.newSingleThreadExecutor()) {
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        executor.submit(() -> accounts.forceLogout(admin, ownerId)).get(2, TimeUnit.SECONDS);
        assertEquals(1, release.getCount());
      } finally {
        release.countDown();
      }
      var result = future.get(5, TimeUnit.SECONDS);
      assertEquals(401, result.statusCode());
      assertFalse(result.body().contains(MARKER));
      assertEquals(0, turns());
    }
  }
}
