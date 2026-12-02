package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.*;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.content.DocumentMetadataService;
import cn.zhixu.knowledge.content.GovernanceService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {"spring.config.import=", "knowledge.bootstrap.password="})
@ActiveProfiles("test")
@Import(MetadataGovernanceTest.FixedTime.class)
@Transactional
class MetadataGovernanceTest {
  static final Instant NOW = Instant.parse("2026-11-14T08:00:00Z");

  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock metadataTestClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired ContentService content;
  @Autowired DocumentMetadataService metadata;
  @Autowired GovernanceService governance;
  long library;
  String owner, editor, reader, outsider;

  @BeforeEach
  void setup() throws Exception {
    try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
      String address = connection.getMetaData().getURL();
      if (!address.startsWith("jdbc:h2:mem:")
          && !address.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?"))
        throw new IllegalStateException(
            "Metadata checks require the dedicated disposable test database");
    }
    String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    owner = "meta_owner_" + suffix;
    editor = "meta_editor_" + suffix;
    reader = "meta_reader_" + suffix;
    outsider = "meta_outside_" + suffix;
    for (String username : List.of(owner, editor, reader, outsider))
      jdbc.update(
          "INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES"
              + " (?,'unused',?,'USER')",
          username,
          username);
    library = content.createLibrary(owner, "元数据治理验证" + suffix, "");
    content.member(owner, library, id(editor), "EDITOR");
    content.member(owner, library, id(reader), "READER");
  }

  long id(String username) {
    return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?", Long.class, username);
  }

  long document(String name, boolean publish) {
    long document =
        content.upload(
            editor,
            library,
            name + ".txt",
            (name + "原始正文" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
    if (publish) {
      content.transition(editor, document, 0, "submit");
      content.transition(owner, document, 1, "approve");
    }
    return document;
  }

  long version(long document) {
    return content.read(owner, document).version();
  }

  int failure(Runnable operation) {
    return assertThrows(ApiException.class, operation::run).status;
  }

  void validity(long document, Instant from, Instant until, Long replacement) {
    metadata.saveValidity(owner, document, from, until, replacement, version(document));
  }

  @Test
  void defaultMetadataIsReadableAndDoesNotRequireAnEagerRow() {
    long document = document("默认资料", true);
    jdbc.update("DELETE FROM document_metadata WHERE document_id=?", document);
    var row = metadata.read(reader, document);
    assertEquals("", row.source());
    assertEquals("", row.attribution());
    assertEquals("ACTIVE", row.validityState());
    assertNotNull(row.updatedAt());
    assertFalse(row.canEdit());
    assertFalse(row.canManageValidity());
    assertTrue(metadata.read(editor, document).canEdit());
    assertTrue(metadata.read(owner, document).canManageValidity());
  }

  @Test
  void editingMetadataPreservesOriginalIdentityHashAndTextAndRebuildsTitleIndex() {
    long document = document("原标题", true);
    var original = content.read(owner, document);
    metadata.saveMetadata(editor, document, " 新标题 ", " 企业资料室 ", " 业务作者 ", original.version());
    var current = content.read(owner, document);
    var row = metadata.read(reader, document);
    assertEquals("新标题", current.title());
    assertEquals("企业资料室", row.source());
    assertEquals("业务作者", row.attribution());
    assertEquals(original.sha256(), current.sha256());
    assertEquals(original.authorId(), current.authorId());
    assertEquals(original.content(), current.content());
    assertEquals(original.byteSize(), current.byteSize());
    assertEquals(original.version() + 1, current.version());
    assertEquals(
        "新标题",
        jdbc.queryForObject(
            "SELECT search_text FROM document_search_chunk WHERE document_id=? AND chunk_number=0",
            String.class,
            document));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_event WHERE resource_id=? AND"
                + " action='DOCUMENT_METADATA_SAVED'",
            Integer.class,
            Long.toString(document)));
  }

  @Test
  void staleMetadataAndValidityWritesCannotOverwriteNewerState() {
    long document = document("并发资料", true);
    long old = version(document);
    metadata.saveMetadata(editor, document, "先提交标题", "原来源", "", old);
    assertEquals(
        409, failure(() -> metadata.saveMetadata(editor, document, "迟到标题", "新来源", "", old)));
    assertEquals(
        409,
        failure(() -> metadata.saveValidity(owner, document, NOW, NOW.plusSeconds(60), null, old)));
    assertEquals("先提交标题", metadata.read(reader, document).title());
    assertNull(metadata.read(reader, document).effectiveFrom());
  }

  @Test
  void metadataAndValidityEnforceIndependentRolesAndResourceAccess() {
    long document = document("角色资料", true);
    long version = version(document);
    assertEquals(
        403, failure(() -> metadata.saveMetadata(reader, document, "读者标题", "", "", version)));
    assertEquals(
        403, failure(() -> metadata.saveValidity(editor, document, null, null, null, version)));
    assertEquals(404, failure(() -> metadata.read(outsider, document)));
    governance.access(owner, document, true, List.of(id(editor)), version);
    assertEquals(
        404, failure(() -> metadata.saveMetadata(owner, document, "负责人越权", "", "", version + 1)));
  }

  @Test
  void invalidDatesAndMicrosecondCollapsedIntervalsAreRejectedBeforeWriting() {
    long document = document("日期校验", true);
    long version = version(document);
    assertEquals(
        400, failure(() -> metadata.saveValidity(owner, document, NOW, NOW, null, version)));
    assertEquals(
        400,
        failure(
            () -> metadata.saveValidity(owner, document, NOW.plusSeconds(1), NOW, null, version)));
    assertEquals(
        400,
        failure(
            () ->
                metadata.saveValidity(
                    owner, document, NOW.plusNanos(1), NOW.plusNanos(999), null, version)));
    assertEquals(
        400,
        failure(
            () ->
                metadata.saveValidity(
                    owner, document, Instant.parse("0999-12-31T00:00:00Z"), null, null, version)));
    assertEquals(version, version(document));
  }

  @Test
  void datesAfter2038RoundTripWithUtcAndMicrosecondPrecision() {
    long document = document("长期制度", true);
    Instant from = Instant.parse("2100-03-01T12:34:56.123456789Z");
    Instant until = Instant.parse("2200-04-02T01:02:03.654321999Z");
    validity(document, from, until, null);
    var row = metadata.read(reader, document);
    assertEquals(Instant.parse("2100-03-01T12:34:56.123456Z"), row.effectiveFrom());
    assertEquals(Instant.parse("2200-04-02T01:02:03.654321Z"), row.expiresAt());
    assertEquals("NOT_YET_EFFECTIVE", row.validityState());
  }

  @Test
  void effectiveStartIsInclusiveAndExpiryIsExclusiveUsingOneClock() {
    long document = document("时间边界", true);
    validity(document, NOW, NOW.plusSeconds(1), null);
    assertEquals("ACTIVE", metadata.read(reader, document).validityState());
    validity(document, NOW.minusSeconds(1), NOW, null);
    assertEquals("EXPIRED", metadata.read(reader, document).validityState());
    assertEquals("ACTIVE", DocumentMetadataService.temporalState(NOW, NOW.plusSeconds(1), NOW));
    assertEquals(
        "EXPIRED",
        DocumentMetadataService.temporalState(NOW, NOW.plusSeconds(1), NOW.plusSeconds(1)));
  }

  @Test
  void replacementsRejectDraftForeignAndSelfTargets() {
    long source = document("待替代", true), draft = document("未发布替代", false);
    assertEquals(400, failure(() -> validity(source, null, null, source)));
    assertEquals(400, failure(() -> validity(source, null, null, draft)));
    long foreign = content.createLibrary(owner, "外库", "");
    content.member(owner, foreign, id(editor), "EDITOR");
    long other =
        content.upload(editor, foreign, "外库替代.txt", "外库正文".getBytes(StandardCharsets.UTF_8));
    content.transition(editor, other, 0, "submit");
    content.transition(owner, other, 1, "approve");
    assertEquals(400, failure(() -> validity(source, null, null, other)));
    assertNull(metadata.read(reader, source).replacementDocumentId());
  }

  @Test
  void replacementsRejectCyclesWithoutChangingExistingEdges() {
    long a = document("链甲", true), b = document("链乙", true), c = document("链丙", true);
    validity(a, null, null, b);
    validity(b, null, null, c);
    assertEquals(400, failure(() -> validity(c, null, null, a)));
    assertEquals(b, metadata.read(reader, a).replacementDocumentId());
    assertEquals(c, metadata.read(reader, b).replacementDocumentId());
    assertNull(metadata.read(reader, c).replacementDocumentId());
  }

  @Test
  void replacementDetailsAreHiddenWhenTheReaderCannotReadTheTarget() {
    long source = document("公开旧制度", true), target = document("受限新制度", true);
    validity(source, null, null, target);
    governance.access(owner, target, true, List.of(id(owner), id(editor)), version(target));
    var row = metadata.read(reader, source);
    assertTrue(row.replacementRestricted());
    assertNull(row.replacementDocumentId());
    assertNull(row.replacementTitle());
    assertEquals("SUPERSEDED", row.validityState());
    assertEquals(target, metadata.read(owner, source).replacementDocumentId());
  }

  @Test
  void anActiveDescendantSupersedesTheRootAcrossAnExpiredIntermediate() {
    long a = document("制度一", true), b = document("制度二", true), c = document("制度三", true);
    validity(a, null, null, b);
    validity(b, NOW.minusSeconds(60), NOW, c);
    assertEquals("SUPERSEDED", metadata.read(reader, a).validityState());
    assertEquals("EXPIRED", metadata.read(reader, b).validityState());
    assertEquals("ACTIVE", metadata.read(reader, c).validityState());
    validity(c, NOW.plusSeconds(60), null, null);
    assertEquals("ACTIVE", metadata.read(reader, a).validityState());
  }

  @Test
  void replacementDepthLimitIncludesTheExistingUpstreamChain() {
    var documents = new ArrayList<Long>();
    for (int i = 0; i < 66; i++) documents.add(document("深度" + i, true));
    for (int i = 0; i < 64; i++)
      jdbc.update(
          "UPDATE document_metadata SET replacement_document_id=? WHERE document_id=?",
          documents.get(i + 1),
          documents.get(i));
    long tail = documents.get(64), next = documents.get(65);
    assertEquals(400, failure(() -> validity(tail, null, null, next)));
    assertNull(metadata.read(owner, tail).replacementDocumentId());
  }

  @Test
  void archivedLibrariesRemainReadableButRejectMetadataChanges() {
    long document = document("归档资料", true);
    long libraryVersion =
        jdbc.queryForObject(
            "SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    governance.lifecycle(owner, library, "archive", libraryVersion);
    assertFalse(metadata.read(owner, document).canEdit());
    assertEquals(
        409,
        failure(() -> metadata.saveMetadata(owner, document, "归档改名", "", "", version(document))));
  }

  @Test
  void disabledAndForcedPasswordChangeAccountsCannotReadOrWriteMetadata() {
    long document = document("账号资料", true);
    jdbc.update("UPDATE app_user SET must_change_password=TRUE WHERE username=?", reader);
    assertEquals(403, failure(() -> metadata.read(reader, document)));
    jdbc.update(
        "UPDATE app_user SET must_change_password=FALSE,enabled=FALSE WHERE username=?", reader);
    assertEquals(401, failure(() -> metadata.read(reader, document)));
  }

  @Test
  void textFieldLimitsAndClearingValidityPreserveTheDocumentBody() {
    long document = document("字段限制", true);
    long version = version(document);
    assertEquals(400, failure(() -> metadata.saveMetadata(editor, document, " ", "", "", version)));
    assertEquals(
        400,
        failure(() -> metadata.saveMetadata(editor, document, "界".repeat(201), "", "", version)));
    assertEquals(
        400,
        failure(() -> metadata.saveMetadata(editor, document, "标题", "源".repeat(513), "", version)));
    assertEquals(
        400,
        failure(() -> metadata.saveMetadata(editor, document, "标题", "", "作者".repeat(61), version)));
    String body = content.read(owner, document).content();
    validity(document, NOW.minusSeconds(1), NOW, null);
    validity(document, null, null, null);
    assertEquals("ACTIVE", metadata.read(reader, document).validityState());
    assertEquals(body, content.read(owner, document).content());
  }
}
