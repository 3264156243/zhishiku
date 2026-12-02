package cn.zhixu.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.zhixu.knowledge.content.ContentRepository;
import java.sql.DriverManager;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class PersonalLibraryMigrationTest {
  @Test
  void upgradePreservesExistingLibraryScopeAndMembership() throws Exception {
    String url = "jdbc:h2:mem:personal_library_upgrade;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
    try (var connection = DriverManager.getConnection(url, "sa", "")) {
      var flyway = Flyway.configure().locations("classpath:db/migration", "classpath:db/vendor/h2")
          .dataSource(url, "sa", "");
      flyway.target("77").load().migrate();
      var jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      jdbc.update("""
          INSERT INTO app_user(id,username,password_hash,display_name,system_role)
          VALUES (101,'existing_owner','unused','负责人','USER'),
                 (102,'existing_reader','unused','读者','USER')
          """);
      jdbc.update("""
          INSERT INTO knowledge_library(id,name,description,owner_id,version,quota_bytes)
          VALUES (103,'既有库','旧授权回归样本',101,7,209715200)
          """);
      jdbc.update("""
          INSERT INTO library_member(library_id,user_id,member_role,can_download)
          VALUES (103,101,'OWNER',TRUE),(103,102,'READER',FALSE)
          """);
      var before =
          jdbc.queryForList("SELECT * FROM library_member WHERE library_id=103 ORDER BY user_id");

      assertEquals(1, flyway.target("78").load().migrate().migrationsExecuted);
      jdbc.update("""
          INSERT INTO knowledge_library(id,name,description,owner_id,library_type,publish_mode)
          VALUES (104,'本人私库','',101,'PERSONAL','DIRECT_PUBLISH')
          """);
      jdbc.update("""
          INSERT INTO library_member(library_id,user_id,member_role,can_download)
          VALUES (104,101,'OWNER',TRUE)
          """);
      assertEquals(1, flyway.target("79").load().migrate().migrationsExecuted);
      jdbc.update("INSERT INTO department(id,code,name) VALUES (105,'migration_team','迁移部门')");
      jdbc.update("""
          INSERT INTO knowledge_library(id,name,description,owner_id,library_type,department_id)
          VALUES (106,'迁移部门库','',101,'DEPARTMENT',105)
          """);
      jdbc.update("""
          INSERT INTO library_member(library_id,user_id,member_role,can_download) VALUES (106,101,'OWNER',TRUE)
          """);
      jdbc.update("""
          INSERT INTO library_department_grant(library_id,department_id,member_role,can_download)
          VALUES (106,105,'READER',FALSE)
          """);
      assertEquals(1, flyway.target("80").load().migrate().migrationsExecuted);

      assertEquals(1, flyway.target("81").load().migrate().migrationsExecuted);
      jdbc.update("UPDATE knowledge_library SET reserved_bytes=24 WHERE id=103");
      jdbc.update(
          """
          INSERT INTO upload_session(id,library_id,actor_id,filename,byte_size,sha256,chunk_size,chunk_count,expires_at)
          VALUES ('upgrade-open',103,101,'原上传.md',24,?,4194304,1,?)
          """,
          "f".repeat(64),
          java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(3600)));
      var preUpgrade = jdbc.queryForMap("SELECT * FROM upload_session WHERE id='upgrade-open'");
      assertEquals(1, flyway.target("82").load().migrate().migrationsExecuted);
      var repository = new ContentRepository(jdbc, null);
      var capacity = repository.capacity(103);
      assertEquals(0, capacity.documentLimit());
      assertEquals(24, capacity.reservedBytes());
      assertEquals(1, capacity.reservedDocuments());
      org.junit.jupiter.api.Assertions.assertNull(capacity.availableDocuments());
      assertEquals(preUpgrade, jdbc.queryForMap("SELECT * FROM upload_session WHERE id='upgrade-open'"));
      assertEquals("OWNER_ONLY", repository.libraries(101).stream().filter(l -> l.id() == 104)
          .findFirst().orElseThrow().visibility());
      assertEquals("DEPARTMENT_MEMBERS", repository.libraries(101).getFirst().visibility());
      assertEquals(1, repository.libraries(102).size());
      var reader = repository.libraries(102).getFirst();
      assertEquals(103, reader.id());
      assertEquals("既有库", reader.name());
      assertEquals(101, reader.ownerId());
      assertEquals(7, reader.version());
      assertEquals(209715200, reader.quotaBytes());
      assertEquals("LEGACY", reader.libraryType());
      assertEquals("EXPLICIT_MEMBERS", reader.visibility());
      assertEquals("READER", reader.memberRole());
      assertEquals(
          before,
          jdbc.queryForList("SELECT * FROM library_member WHERE library_id=103 ORDER BY user_id"));
    }
  }
}
