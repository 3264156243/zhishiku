package cn.zhixu.knowledge;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.ActiveProfiles;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties={"spring.config.import=", "knowledge.bootstrap.password=", "knowledge.login.attempts-per-minute=200", "knowledge.upload.chunk-size=1024"})
@ActiveProfiles("test")
@AutoConfigureMockMvc
class SecurityWorkflowTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper mapper;
    @Autowired ContentService content;
    @Autowired cn.zhixu.knowledge.organization.OrganizationService organization;
    @Autowired cn.zhixu.knowledge.processing.TaskService tasks;
    @Autowired cn.zhixu.knowledge.content.GovernanceService governance;
    @Autowired cn.zhixu.knowledge.storage.LocalObjectStore storage;
    @Autowired cn.zhixu.knowledge.content.ClassificationService classification;
    @Autowired cn.zhixu.knowledge.processing.UploadService uploads;
    @Autowired cn.zhixu.knowledge.content.RevisionService revisions;
    static final String PASSWORD="Isolated-Test-Password-2026!";
    MockHttpSession owner,editor,reader,admin,outsider;
    long library,editorId,readerId;

    @BeforeEach void setup()throws Exception{
        try(var connection=java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            String url=connection.getMetaData().getURL();
            if(!url.startsWith("jdbc:h2:mem:") && !url.matches("jdbc:mysql://[^/]+/zhixu_security_test(?:\\?.*)?")) throw new IllegalStateException("Refusing destructive test setup outside isolated test database");
        }
        jdbc.update("UPDATE department SET parent_id=NULL");
        jdbc.update("UPDATE library_folder SET parent_id=NULL");
        for(String table:List.of("web_capture_result","web_capture_request","purge_object_cleanup","purge_ledger_outbox","document_purge"))
            jdbc.update("DELETE FROM "+table);
        for(String table:List.of("document_provenance_source","document_provenance_library","note_library_submission","personal_note_origin","personal_note_tag","personal_note_folder","personal_note_group","conversation_turn","knowledge_conversation","personal_document_favorite","personal_search_history","library_reminder_policy","document_metadata_history","governance_todo_acknowledgement","document_metadata",
            "document_search_chunk","audit_event","note_revision","personal_note","document_tag","document_text_chunk","revision_text_chunk","document_revision","document_acl","document_task","upload_chunk","upload_session","knowledge_document","library_tag","library_folder","library_member","knowledge_library","password_history","app_user","department"))jdbc.update("DELETE FROM "+table);
        String hash=encoder.encode(PASSWORD);
        for(String username:List.of("owner","editor","reader","admin","outsider"))jdbc.update("INSERT INTO app_user(username,password_hash,display_name,system_role) VALUES (?,?,?,?)",username,hash,username,username.equals("admin")?"ADMIN":"USER");
        owner=login("owner");editor=login("editor");reader=login("reader");admin=login("admin");outsider=login("outsider");
        editorId=id("editor");readerId=id("reader");
        library=resultId(mvc.perform(post("/api/libraries").session(owner).with(csrf()).contentType("application/json").content("{\"name\":\"研发制度\",\"description\":\"隔离测试资料\"}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        grant(editorId,"EDITOR");grant(readerId,"READER");
    }
    MockHttpSession login(String username)throws Exception{return (MockHttpSession)mvc.perform(post("/api/auth/login").with(csrf()).param("username",username).param("password",PASSWORD)).andExpect(status().isOk()).andReturn().getRequest().getSession(false);}
    long id(String name){return jdbc.queryForObject("SELECT id FROM app_user WHERE username=?",Long.class,name);}
    long resultId(String json)throws Exception{return mapper.readTree(json).get("id").asLong();}
    void grant(long user,String role)throws Exception{mvc.perform(put("/api/libraries/"+library+"/members").session(owner).with(csrf()).contentType("application/json").content(mapper.writeValueAsString(Map.of("userId",user,"role",role)))).andExpect(status().isOk());}
    long upload()throws Exception{return upload(editor,"差旅标准.md","上海住宿标准500元/人/天。".getBytes(StandardCharsets.UTF_8));}
    long upload(MockHttpSession session,String filename,byte[] bytes)throws Exception{return resultId(mvc.perform(multipart("/api/libraries/"+library+"/documents").file(new MockMultipartFile("file",filename,"text/plain",bytes)).session(session).with(csrf())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());}
    void transition(MockHttpSession session,long document,long version,String action,int status)throws Exception{mvc.perform(post("/api/documents/"+document+"/transition").session(session).with(csrf()).contentType("application/json").content(mapper.writeValueAsString(Map.of("version",version,"action",action)))).andExpect(status().is(status));}
    void publish(long document)throws Exception{transition(editor,document,0,"submit",200);transition(owner,document,1,"approve",200);}

    byte[] downloadOriginal(long document) throws Exception {
        var output = new java.io.ByteArrayOutputStream();
        governance.download("owner",document,(filename,length)->output);
        return output.toByteArray();
    }
    long queued() throws Exception { return upload(editor,"待处理.pdf","%PDF-test-fixture".getBytes(StandardCharsets.UTF_8)); }
    String sha(byte[] bytes) throws Exception { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
    byte[] uploadBytes() { return "企业分片上传校验。\n".repeat(130).getBytes(StandardCharsets.UTF_8); }
    cn.zhixu.knowledge.processing.UploadService.Session startUpload(byte[] bytes) throws Exception {
        return uploads.begin("editor", library, "分片资料.txt", bytes.length, sha(bytes));
    }
    void putChunks(cn.zhixu.knowledge.processing.UploadService.Session session, byte[] bytes) throws Exception {
        for (int index=0; index<session.chunkCount(); index++) {
            byte[] chunk=java.util.Arrays.copyOfRange(bytes,index*session.chunkSize(),Math.min(bytes.length,(index+1)*session.chunkSize()));
            uploads.put("editor",session.id(),index,sha(chunk),new java.io.ByteArrayInputStream(chunk));
        }
    }
    @Test void folderMovesRejectCyclesAndCrossLibraryParents() {
        long parent=classification.folder("editor",library,null,"制度",null,0);
        long child=classification.folder("editor",library,null,"费用",parent,0);
        assertThrows(ApiException.class,()->classification.folder("editor",library,parent,"制度",child,0));
        long foreign=content.createLibrary("outsider","外部库","");
        long foreignFolder=classification.folder("outsider",foreign,null,"外部目录",null,0);
        assertThrows(ApiException.class,()->classification.folder("editor",library,null,"越界",foreignFolder,0));
        assertNull(classification.folders("editor",library).stream().filter(item->item.id()==parent).findFirst().orElseThrow().parentId());
    }
    @Test void folderDepthDuplicatesAndReadOnlyRolesAreEnforced() {
        Long parent=null;
        for(int depth=0;depth<10;depth++) parent=classification.folder("editor",library,null,"目录"+depth,parent,0);
        Long last=parent;
        assertThrows(ApiException.class,()->classification.folder("editor",library,null,"超深",last,0));
        assertThrows(ApiException.class,()->classification.folder("editor",library,null,"目录0",null,0));
        assertThrows(ApiException.class,()->classification.tag("reader",library,null,"无权标签",0));
    }
    @Test void concurrentFolderMovesCannotCreateCycle() throws Exception {
        long first=classification.folder("editor",library,null,"甲",null,0);
        long second=classification.folder("editor",library,null,"乙",null,0);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var results=workers.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                ()->{try{classification.folder("editor",library,first,"甲",second,0);return true;}catch(ApiException failure){return false;}},
                ()->{try{classification.folder("editor",library,second,"乙",first,0);return true;}catch(ApiException failure){return false;}}));
            assertNotEquals(results.get(0).get(),results.get(1).get());
        }
    }
    @Test void documentClassificationKeepsAuthorizationAndSupportsFilters() throws Exception {
        long document=upload();publish(document);
        long folder=classification.folder("editor",library,null,"费用",null,0);
        long tag=classification.tag("editor",library,null,"制度",0);
        long version=content.read("editor",document).version();
        classification.organize("editor",document,folder,List.of(tag),version);
        assertEquals(document,content.documents("reader",library,folder,tag).getFirst().id());
        assertTrue(content.documents("reader",library,0L,null).isEmpty());
        assertThrows(ApiException.class,()->classification.organize("editor",document,null,List.of(),version));
        governance.access("owner",document,true,List.of(editorId),content.read("editor",document).version());
        assertTrue(content.documents("reader",library,folder,tag).isEmpty());
        assertThrows(ApiException.class,()->classification.organization("reader",document));
        assertThrows(ApiException.class,()->classification.deleteFolder("editor",library,folder,0));
    }
    @Test void tagsRejectForeignLinksAndRemoveAssociationsOnDeletion() throws Exception {
        long document=upload();long other=content.createLibrary("outsider","外部","");
        long foreign=classification.tag("outsider",other,null,"外部标签",0);
        assertThrows(ApiException.class,()->classification.organize("editor",document,null,List.of(foreign),0));
        long tag=classification.tag("editor",library,null,"研发",0);
        classification.organize("editor",document,null,List.of(tag),0);
        classification.deleteTag("editor",library,tag,0);
        assertTrue(classification.organization("editor",document).tagIds().isEmpty());
    }
    @Test void archivedLibraryRejectsClassificationWrites() {
        governance.lifecycle("owner",library,"archive",0);
        assertThrows(ApiException.class,()->classification.folder("editor",library,null,"只读",null,0));
        assertThrows(ApiException.class,()->classification.tag("editor",library,null,"只读",0));
    }
    @Test void chunkUploadResumesAndCompletionIsIdempotent() throws Exception {
        byte[] bytes=uploadBytes();var session=startUpload(bytes);
        putChunks(session,bytes);
        assertEquals(session.chunkCount(),uploads.status("editor",session.id()).received().size());
        assertEquals(session.id(),startUpload(bytes).id());
        long document=uploads.complete("editor",session.id());
        assertEquals(document,uploads.complete("editor",session.id()));
        assertEquals(new String(bytes,StandardCharsets.UTF_8),content.read("editor",document).content());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM upload_chunk",Long.class));
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_bytes FROM knowledge_library WHERE id=?",Long.class,library));
        assertEquals((long)bytes.length,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void chunkWritesAreIdempotentAndRejectContentReplacement() throws Exception {
        var session=startUpload(uploadBytes());byte[] first=java.util.Arrays.copyOf(uploadBytes(),session.chunkSize());
        uploads.put("editor",session.id(),0,sha(first),new java.io.ByteArrayInputStream(first));
        uploads.put("editor",session.id(),0,sha(first),new java.io.ByteArrayInputStream(first));
        assertEquals(List.of(0),uploads.status("editor",session.id()).received());
        byte[] different=new byte[first.length];
        assertThrows(ApiException.class,()->uploads.put("editor",session.id(),0,sha(different),new java.io.ByteArrayInputStream(different)));
        assertThrows(ApiException.class,()->uploads.complete("editor",session.id()));
    }
    @Test void concurrentUploadCompletionProducesOneDocument() throws Exception {
        byte[] bytes=uploadBytes();var session=startUpload(bytes);putChunks(session,bytes);
        try(var workers=Executors.newFixedThreadPool(2)) {
            var results=workers.invokeAll(List.<java.util.concurrent.Callable<Long>>of(
                ()->uploads.complete("editor",session.id()),()->uploads.complete("editor",session.id())));
            assertEquals(results.get(0).get(),results.get(1).get());
        }
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document",Long.class));
    }
    @Test void badChunkChecksumAndOversizedChunkLeaveNoReceipt() throws Exception {
        var session=startUpload(uploadBytes());byte[] chunk=new byte[session.chunkSize()+1];
        assertThrows(ApiException.class,()->uploads.put("editor",session.id(),0,sha(chunk),new java.io.ByteArrayInputStream(chunk)));
        byte[] valid=java.util.Arrays.copyOf(uploadBytes(),session.chunkSize());
        assertThrows(ApiException.class,()->uploads.put("editor",session.id(),0,"0".repeat(64),new java.io.ByteArrayInputStream(valid)));
        assertTrue(uploads.status("editor",session.id()).received().isEmpty());
    }
    @Test void uploadReservationPreventsQuotaOvercommitAndCancellationReleasesIt() throws Exception {
        byte[] bytes=uploadBytes();governance.settings("owner",library,"容量库","",bytes.length,0);
        var session=startUpload(bytes);
        assertThrows(ApiException.class,()->content.upload("editor",library,"额外.txt",new byte[]{65}));
        uploads.cancel("editor",session.id());
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_bytes FROM knowledge_library WHERE id=?",Long.class,library));
        assertNotNull(startUpload(bytes));
    }
    @Test void uploadSessionsRemainActorScopedAndHonorRevocation() throws Exception {
        var session=startUpload(uploadBytes());
        assertThrows(ApiException.class,()->uploads.status("owner",session.id()));
        assertThrows(ApiException.class,()->uploads.begin("reader",library,"x.txt",1,sha(new byte[]{65})));
        content.revoke("owner",library,editorId);
        assertThrows(ApiException.class,()->uploads.complete("editor",session.id()));
    }
    @Test void expiredUploadAndLibraryRecyclingReleaseReservedCapacity() throws Exception {
        var expired=startUpload(uploadBytes());
        jdbc.update("UPDATE upload_session SET expires_at=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),expired.id());
        uploads.expire(expired.id());assertEquals("EXPIRED",uploads.status("editor",expired.id()).state());
        var active=startUpload(uploadBytes());
        long version=jdbc.queryForObject("SELECT version FROM knowledge_library WHERE id=?",Long.class,library);
        governance.lifecycle("owner",library,"delete",version);
        assertEquals("CANCELLED",jdbc.queryForObject("SELECT state FROM upload_session WHERE id=?",String.class,active.id()));
        assertEquals(0L,jdbc.queryForObject("SELECT reserved_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void fullFileHashFailureRetainsResumableChunksWithoutCreatingDocument() throws Exception {
        byte[] bytes=uploadBytes();var session=uploads.begin("editor",library,"校验.txt",bytes.length,"0".repeat(64));putChunks(session,bytes);
        assertThrows(ApiException.class,()->uploads.complete("editor",session.id()));
        assertEquals("OPEN",uploads.status("editor",session.id()).state());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document",Long.class));
    }
    @Test void newRevisionLeavesPublishedContentAvailableUntilIndependentApproval() throws Exception {
        long document=upload();publish(document);String old=content.read("reader",document).content();
        long number=revisions.create("editor",document,content.read("editor",document).version(),"修订.txt","新标准600元".getBytes(StandardCharsets.UTF_8),"提高标准");
        assertEquals(old,content.read("reader",document).content());assertEquals(1,revisions.list("reader",document).size());
        revisions.transition("editor",document,number,0,"submit");
        assertThrows(ApiException.class,()->revisions.transition("editor",document,number,1,"approve"));
        revisions.transition("owner",document,number,1,"approve");
        assertEquals("新标准600元",content.read("reader",document).content());assertEquals(number,content.read("reader",document).contentRevision());
    }
    @Test void historicalReferencesRemainStableAfterRestoringAsNewRevision() throws Exception {
        long document=upload();publish(document);
        long second=revisions.create("editor",document,content.read("editor",document).version(),"修订.txt","标准600元".getBytes(StandardCharsets.UTF_8),"");
        revisions.transition("editor",document,second,0,"submit");revisions.transition("owner",document,second,1,"approve");
        long third=revisions.restore("editor",document,1,content.read("editor",document).version());
        assertEquals("标准600元",content.read("reader",document).content());
        revisions.transition("editor",document,third,0,"submit");revisions.transition("owner",document,third,1,"approve");
        assertEquals("标准600元",revisions.preview("reader",document,second).content());
        assertTrue(content.read("reader",document).content().contains("500"));
    }
    @Test void revisionsHonorCurrentAclAndNeverGiveAdminContentAccess() throws Exception {
        long document=upload();publish(document);
        assertThrows(ApiException.class,()->revisions.list("admin",document));
        governance.access("owner",document,true,List.of(editorId),content.read("editor",document).version());
        assertThrows(ApiException.class,()->revisions.preview("reader",document,1));
        assertThrows(ApiException.class,()->revisions.download("owner",document,1,(filename,length)->new java.io.ByteArrayOutputStream()));
    }
    @Test void revisionCreationChecksStaleVersionsAndAllowsOnlyOnePendingCandidate() throws Exception {
        long document=upload();publish(document);long version=content.read("editor",document).version();
        long number=revisions.create("editor",document,version,"修订.md","修订".getBytes(StandardCharsets.UTF_8),"");
        assertThrows(ApiException.class,()->revisions.create("editor",document,version,"再次.md",new byte[]{65},""));
        assertThrows(ApiException.class,()->revisions.create("editor",document,content.read("editor",document).version(),"再次.md",new byte[]{65},""));
        revisions.transition("editor",document,number,0,"cancel");
        assertNotNull(revisions.create("editor",document,content.read("editor",document).version(),"再次.md",new byte[]{65},""));
    }
    @Test void concurrentRevisionCreationCannotOverwritePublishedContent() throws Exception {
        long document=upload();publish(document);long version=content.read("editor",document).version();
        try(var workers=Executors.newFixedThreadPool(2)) {
            var results=workers.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                ()->{try{revisions.create("editor",document,version,"甲.txt",new byte[]{65},"");return true;}catch(ApiException failure){return false;}},
                ()->{try{revisions.create("editor",document,version,"乙.txt",new byte[]{66},"");return true;}catch(ApiException failure){return false;}}));
            assertNotEquals(results.get(0).get(),results.get(1).get());
        }
        assertTrue(content.read("reader",document).content().contains("500"));
    }
    @Test void cancelledAndRepeatedRevisionCopiesContinueToConsumeQuota() throws Exception {
        long document=upload();publish(document);var original=content.read("editor",document);
        byte[] bytes="修订内容".getBytes(StandardCharsets.UTF_8);
        long libraryVersion=jdbc.queryForObject("SELECT version FROM knowledge_library WHERE id=?",Long.class,library);
        governance.settings("owner",library,"版本配额","",original.byteSize()+bytes.length,libraryVersion);
        long revision=revisions.create("editor",document,original.version(),"修订.txt",bytes,"");
        revisions.transition("editor",document,revision,0,"cancel");
        assertThrows(ApiException.class,()->revisions.create("editor",document,content.read("editor",document).version(),"相同内容.txt",bytes,""));
        assertThrows(ApiException.class,()->revisions.restore("editor",document,1,content.read("editor",document).version()));
        assertEquals(original.byteSize()+bytes.length,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void largeTextSurvivesSmallDatabasePacketsAndKeepsSearchBoundaries() throws Exception {
        String text="甲".repeat(65534)+"跨段检索词😀"+"乙".repeat(120000);
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        long document=upload(editor,"大文本.txt",bytes);publish(document);
        assertEquals(text,content.read("reader",document).content());
        assertEquals(document,content.search("reader","跨段检索词😀").getFirst().id());
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM document_text_chunk WHERE document_id=?",Long.class,document)>1);
        assertEquals(0L,jdbc.queryForObject("SELECT OCTET_LENGTH(original_data) FROM knowledge_document WHERE id=?",Long.class,document));
        assertArrayEquals(bytes,downloadOriginal(document));
        assertEquals(text,revisions.preview("reader",document,1).content());
    }
    @Test void segmentedRevisionsPublishAndRestoreExactUnicodeContent() throws Exception {
        long document=upload();publish(document);
        String text="😀界".repeat(80000);byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        long revision=revisions.create("editor",document,content.read("editor",document).version(),"长修订.txt",bytes,"");
        revisions.transition("editor",document,revision,0,"submit");revisions.transition("owner",document,revision,1,"approve");
        assertEquals(text,content.read("reader",document).content());
        long next=revisions.restore("editor",document,1,content.read("editor",document).version());
        revisions.transition("editor",document,next,0,"submit");revisions.transition("owner",document,next,1,"approve");
        assertEquals(text,revisions.preview("reader",document,revision).content());
        assertTrue(content.read("reader",document).content().contains("500"));
    }
    @Test void largeStructuredParsingPersistsBodyAndLocationsInBoundedSegments() throws Exception {
        long document=queued();var lease=tasks.claim();String text="企业知识资料".repeat(40000);
        var result=new cn.zhixu.knowledge.processing.ParserClient.Result(List.of(new cn.zhixu.knowledge.processing.ParserClient.Segment("第1页",text,1,null,null,null)),List.of());
        tasks.succeed(lease,result);
        var current=content.read("editor",document);
        assertEquals("第1页\n"+text,current.content());
        assertEquals(text,mapper.readTree(current.locationsJson()).get(0).get("text").asText());
    }
    long taskId(long document) { return jdbc.queryForObject("SELECT id FROM document_task WHERE document_id=?",Long.class,document); }
    long taskVersion(long document) { return jdbc.queryForObject("SELECT version FROM document_task WHERE document_id=?",Long.class,document); }
    String parseState(long document) { return jdbc.queryForObject("SELECT parse_state FROM knowledge_document WHERE id=?",String.class,document); }
    cn.zhixu.knowledge.processing.ParserClient.Result parsed() {
        return new cn.zhixu.knowledge.processing.ParserClient.Result(List.of(new cn.zhixu.knowledge.processing.ParserClient.Segment("第1页","差旅上限500元",1,null,null,null)),List.of());
    }
    @Test void processingTaskAndObjectKeysArePermissionScoped() throws Exception {
        long document=queued();
        mvc.perform(get("/api/tasks").session(outsider)).andExpect(content().json("[]"));
        mvc.perform(get("/api/tasks").session(reader)).andExpect(content().json("[]"));
        mvc.perform(get("/api/tasks").session(editor)).andExpect(jsonPath("$[0].documentId").value(document)).andExpect(jsonPath("$[0].leaseToken").doesNotExist());
        mvc.perform(get("/api/documents/"+document).session(editor)).andExpect(jsonPath("objectKey").doesNotExist()).andExpect(jsonPath("parseState").value("QUEUED"));
    }
    @Test void unfinishedDocumentCannotEnterReview() throws Exception { long document=queued();transition(editor,document,0,"submit",409); }
    @Test void completedProcessingPreservesOriginalAndLocations() throws Exception {
        long document=queued();tasks.succeed(tasks.claim(),parsed());
        assertEquals("READY",parseState(document));
        assertTrue(content.read("editor",document).locationsJson().contains("第1页"));
        long version=content.read("editor",document).version();transition(editor,document,version,"submit",200);transition(owner,document,version+1,"approve",200);
        assertArrayEquals("%PDF-test-fixture".getBytes(StandardCharsets.UTF_8),downloadOriginal(document));
    }
    @Test void cancelledTaskRejectsLateSuccess() throws Exception {
        long document=queued();var lease=tasks.claim();tasks.cancel("editor",lease.id(),taskVersion(document));tasks.succeed(lease,parsed());
        assertEquals("CANCELLED",parseState(document));assertEquals("",content.read("editor",document).content());
    }
    @Test void retryRejectsOldLeaseAndStaleVersion() throws Exception {
        long document=queued();var old=tasks.claim();tasks.cancel("editor",old.id(),taskVersion(document));
        long version=taskVersion(document);tasks.retry("editor",old.id(),version);
        assertThrows(ApiException.class,()->tasks.retry("editor",old.id(),version));
        var current=tasks.claim();tasks.succeed(old,parsed());assertEquals("RUNNING",parseState(document));
        tasks.succeed(current,parsed());assertEquals("READY",parseState(document));
    }
    @Test void expiredLeaseCanBeRecoveredAfterRestart() throws Exception {
        long document=queued();var old=tasks.claim();
        jdbc.update("UPDATE document_task SET lease_until=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),old.id());
        var current=tasks.claim();assertNotNull(current);assertEquals(2,current.attempts());assertNotEquals(old.token(),current.token());
        tasks.succeed(old,parsed());assertEquals("RUNNING",parseState(document));tasks.succeed(current,parsed());assertEquals("READY",parseState(document));
    }
    @Test void retryLimitTerminatesQueuedTask() throws Exception {
        long document=queued();jdbc.update("UPDATE document_task SET attempts=max_attempts WHERE document_id=?",document);
        assertNull(tasks.claim());assertEquals("FAILED",parseState(document));
    }
    @Test void revokedSubmitterCannotCommitProcessing() throws Exception {
        long document=queued();var lease=tasks.claim();content.revoke("owner",library,editorId);
        assertFalse(tasks.active(lease));tasks.succeed(lease,parsed());assertEquals("CANCELLED",parseState(document));
    }
    @Test void archivedProcessingPausesWithoutConsumingAttempt() throws Exception {
        long document=queued();
        var oldLease=tasks.claim();
        long version=libraryVersion();
        governance.lifecycle("owner",library,"archive",version);
        assertFalse(tasks.active(oldLease));
        assertEquals("QUEUED",parseState(document));
        assertEquals(0,jdbc.queryForObject("SELECT attempts FROM document_task WHERE id=?",Integer.class,oldLease.id()));
        assertNull(tasks.claim());

        governance.lifecycle("owner",library,"activate",version+1);
        var resumed=tasks.claim();
        assertNotNull(resumed);
        assertNotEquals(oldLease.token(),resumed.token());
        tasks.succeed(oldLease,parsed());
        assertEquals("RUNNING",parseState(document));
        tasks.succeed(resumed,parsed());
        assertEquals("READY",parseState(document));
    }
    @Test void recycledDocumentCancelsTaskAndRestoresForManualRetry() throws Exception {
        long document=queued();var lease=tasks.claim();long version=content.read("editor",document).version();
        governance.deleteDocument("editor",document,version);tasks.succeed(lease,parsed());assertEquals("CANCELLED",parseState(document));
        governance.restoreDocument("owner",document,version+1);tasks.retry("editor",lease.id(),taskVersion(document));assertNotNull(tasks.claim());
    }
    @Test void recycledLibraryCancelsAllActiveTasks() throws Exception {
        long document=queued();var lease=tasks.claim();long version=jdbc.queryForObject("SELECT version FROM knowledge_library WHERE id=?",Long.class,library);
        governance.lifecycle("owner",library,"delete",version);tasks.succeed(lease,parsed());assertEquals("CANCELLED",parseState(document));assertNull(tasks.claim());
    }
    @Test void tightenedDocumentAclBlocksProcessingCommit() throws Exception {
        long document=queued();var lease=tasks.claim();governance.access("owner",document,true,List.of(id("owner")),content.read("editor",document).version());
        tasks.succeed(lease,parsed());assertEquals("CANCELLED",parseState(document));
    }
    @Test void failedProcessingRetainsSingleQuotaCharge() throws Exception {
        long document=queued();long used=jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library);
        var lease=tasks.claim();tasks.fail(lease,new cn.zhixu.knowledge.processing.ParserClient.Failure("SERVICE_UNAVAILABLE","服务暂不可用",true));
        assertEquals("RETRY_WAIT",parseState(document));
        jdbc.update("UPDATE document_task SET next_attempt_at=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),lease.id());
        var second=tasks.claim();tasks.succeed(second,parsed());assertEquals(used,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void invalidUploadRollsBackObjectAndQuota() throws Exception {
        var folder=storage.path("00000000000000000000000000000000").getParent();
        long before;try(var files=java.nio.file.Files.list(folder)){before=files.count();}
        mvc.perform(multipart("/api/libraries/"+library+"/documents").file(new MockMultipartFile("file","伪装.png","image/png",new byte[]{65})).session(editor).with(csrf())).andExpect(status().isUnsupportedMediaType());
        try(var files=java.nio.file.Files.list(folder)){assertEquals(before,files.count());}
        assertEquals(0,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void concurrentWorkersCannotClaimSameTask() throws Exception {
        queued();try(var workers=Executors.newFixedThreadPool(2)){
            var results=workers.invokeAll(List.<java.util.concurrent.Callable<cn.zhixu.knowledge.processing.TaskService.Lease>>of(tasks::claim,tasks::claim));
            int claimed=0;for(var result:results)if(result.get()!=null)claimed++;assertEquals(1,claimed);
        }
    }

    @Test void anonymousCannotReadBusinessData()throws Exception{mvc.perform(get("/api/libraries")).andExpect(status().isUnauthorized());}
    @Test void databaseUsesFreshCommittedPermissionReads()throws Exception{
        try(var connection=java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()){assertEquals(java.sql.Connection.TRANSACTION_READ_COMMITTED,connection.getTransactionIsolation());}
    }
    @Test void accountCreationCannotInjectAdministratorRole()throws Exception{
        mvc.perform(post("/api/admin/users").session(admin).with(csrf()).contentType("application/json").content("{\"username\":\"injected_admin\",\"displayName\":\"普通成员\",\"password\":\"12345678\",\"systemRole\":\"ADMIN\"}")).andExpect(status().isOk());
        assertEquals("USER",jdbc.queryForObject("SELECT system_role FROM app_user WHERE username='injected_admin'",String.class));
    }
    @Test void writesAndLoginRequireCsrf()throws Exception{
        mvc.perform(post("/api/libraries").session(owner).contentType("application/json").content("{\"name\":\"绕过\",\"description\":\"\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/login").param("username","owner").param("password",PASSWORD)).andExpect(status().isForbidden());
    }
    @Test void badPasswordAndUnknownUserHaveSameResponse()throws Exception{
        String first=mvc.perform(post("/api/auth/login").with(csrf()).param("username","owner").param("password","bad")).andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        String second=mvc.perform(post("/api/auth/login").with(csrf()).param("username","not-found").param("password","bad")).andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
        assertEquals(first,second);
    }
    @Test void loginRotatesSessionAndLogoutInvalidatesIt()throws Exception{
        MockHttpSession initial=new MockHttpSession();String oldId=initial.getId();
        var session=(MockHttpSession)mvc.perform(post("/api/auth/login").session(initial).with(csrf()).param("username","owner").param("password",PASSWORD)).andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        assertNotEquals(oldId,session.getId());mvc.perform(post("/api/auth/logout").session(session).with(csrf())).andExpect(status().isNoContent());assertTrue(session.isInvalid());
    }
    @Test void systemAdminCannotReadOthersContent()throws Exception{
        long document=upload();publish(document);
        mvc.perform(get("/api/documents/"+document).session(admin)).andExpect(status().isNotFound());
        mvc.perform(get("/api/libraries").session(admin)).andExpect(content().json("[]"));
        mvc.perform(get("/api/search").param("q","住宿").session(admin)).andExpect(content().json("[]"));
    }
    @Test void readerCannotReadDraftOrUpload()throws Exception{
        long document=upload();mvc.perform(get("/api/documents/"+document).session(reader)).andExpect(status().isNotFound());
        mvc.perform(get("/api/libraries/"+library+"/documents").session(reader)).andExpect(content().json("[]"));
        mvc.perform(multipart("/api/libraries/"+library+"/documents").file(new MockMultipartFile("file","x.txt","text/plain",new byte[]{65})).session(reader).with(csrf())).andExpect(status().isForbidden());
    }
    @Test void publicationRequiresIndependentReviewer()throws Exception{
        long document=upload();transition(editor,document,0,"submit",200);grant(editorId,"REVIEWER");transition(editor,document,1,"approve",403);transition(owner,document,1,"approve",200);
        mvc.perform(get("/api/documents/"+document).session(reader)).andExpect(status().isOk()).andExpect(jsonPath("content").value("上海住宿标准500元/人/天。"));
    }
    @Test void repeatedApprovalIsConflict()throws Exception{long document=upload();publish(document);transition(owner,document,1,"approve",409);assertEquals(2L,jdbc.queryForObject("SELECT version FROM knowledge_document WHERE id=?",Long.class,document));}
    @Test void revokedReaderLosesAllFreshAccess()throws Exception{
        long document=upload();publish(document);mvc.perform(get("/api/documents/"+document).session(reader)).andExpect(status().isOk());
        mvc.perform(delete("/api/libraries/"+library+"/members/"+readerId).session(owner).with(csrf())).andExpect(status().isOk());
        mvc.perform(get("/api/documents/"+document).session(reader)).andExpect(status().isNotFound());
        mvc.perform(get("/api/search").session(reader).param("q","住宿")).andExpect(content().json("[]"));
    }
    @Test void accountDisableAndReenableNeverResurrectsOldSession()throws Exception{
        for(boolean enabled:List.of(false,true))mvc.perform(patch("/api/admin/users/"+readerId+"/enabled").session(admin).with(csrf()).contentType("application/json").content("{\"enabled\":"+enabled+"}")).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(reader)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").session(login("reader"))).andExpect(status().isOk());
    }
    @Test void anonymousLikeUsernameStillRequiresCurrentSessionVersion()throws Exception{
        mvc.perform(post("/api/admin/users").session(admin).with(csrf()).contentType("application/json").content(mapper.writeValueAsString(Map.of("username","anonymousUser","displayName","合法成员","password",PASSWORD)))).andExpect(status().isOk());
        var oldSession=login("anonymousUser");long user=id("anonymousUser");
        for(boolean enabled:List.of(false,true))mvc.perform(patch("/api/admin/users/"+user+"/enabled").session(admin).with(csrf()).contentType("application/json").content("{\"enabled\":"+enabled+"}")).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(oldSession)).andExpect(status().isUnauthorized());
    }
    @Test void nonOwnerCannotGrantOrEscalate()throws Exception{
        mvc.perform(put("/api/libraries/"+library+"/members").session(editor).with(csrf()).contentType("application/json").content("{\"userId\":"+id("outsider")+",\"role\":\"REVIEWER\"}")).andExpect(status().isForbidden());
        mvc.perform(put("/api/libraries/"+library+"/members").session(owner).with(csrf()).contentType("application/json").content("{\"userId\":"+readerId+",\"role\":\"OWNER\"}")).andExpect(status().isBadRequest());
    }
    @Test void passwordsAreHashedAndNeverReturned()throws Exception{
        assertTrue(encoder.matches(PASSWORD,jdbc.queryForObject("SELECT password_hash FROM app_user WHERE username='owner'",String.class)));
        mvc.perform(get("/api/auth/me").session(owner)).andExpect(jsonPath("password").doesNotExist()).andExpect(jsonPath("password_hash").doesNotExist()).andExpect(jsonPath("authVersion").doesNotExist());
        mvc.perform(get("/api/admin/users").session(admin)).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("$2a$"))));
        mvc.perform(get("/api/admin/users").session(reader)).andExpect(status().isForbidden());
    }
    @Test void invalidFormatsAndEncodingDoNotCreateDocuments()throws Exception{
        for(var file:List.of(new MockMultipartFile("file","payload.pdf","application/pdf",new byte[]{65}),new MockMultipartFile("file","bad.txt","text/plain",new byte[]{(byte)0xff}),new MockMultipartFile("file","empty.txt","text/plain",new byte[]{}),new MockMultipartFile("file","binary.md","text/plain",new byte[]{65,0,66}))){
            mvc.perform(multipart("/api/libraries/"+library+"/documents").file(file).session(editor).with(csrf())).andExpect(status().is4xxClientError());
        }
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_document",Long.class));
    }
    @Test void originalBytesAndHashArePreservedAndDuplicatesRollback()throws Exception{
        byte[] bytes="中文\r\n第二行".getBytes(StandardCharsets.UTF_8);long document=upload(editor,"原始.txt",bytes);
        assertArrayEquals(bytes,jdbc.queryForObject("SELECT original_data FROM knowledge_document WHERE id=?",byte[].class,document));
        long before=jdbc.queryForObject("SELECT COUNT(*) FROM audit_event",Long.class);
        mvc.perform(multipart("/api/libraries/"+library+"/documents").file(new MockMultipartFile("file","重复.txt","text/plain",bytes)).session(editor).with(csrf())).andExpect(status().isConflict());
        assertEquals(before,jdbc.queryForObject("SELECT COUNT(*) FROM audit_event",Long.class));
    }
    @Test void searchFiltersStatusAndSqlMetacharactersAreLiteral()throws Exception{
        long document=upload();mvc.perform(get("/api/search").session(reader).param("q","住宿")).andExpect(content().json("[]"));publish(document);
        mvc.perform(get("/api/search").session(reader).param("q","住宿")).andExpect(jsonPath("$[0].id").value(document)).andExpect(jsonPath("$[0].content").doesNotExist());
        mvc.perform(get("/api/search").session(outsider).param("q","住宿")).andExpect(content().json("[]"));
        mvc.perform(get("/api/search").session(reader).param("q","' OR 1=1 --")).andExpect(content().json("[]"));
    }
    @Test void notesEnforceOwnershipAndOptimisticConcurrency()throws Exception{
        long note=resultId(mvc.perform(post("/api/notes").session(editor).with(csrf()).contentType("application/json").content("{\"title\":\"笔记\",\"content\":\"私有\",\"version\":0}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        String body="{\"title\":\"修改\",\"content\":\"v1\",\"version\":0}";
        mvc.perform(put("/api/notes/"+note).session(outsider).with(csrf()).contentType("application/json").content(body)).andExpect(status().isNotFound());
        mvc.perform(put("/api/notes/"+note).session(editor).with(csrf()).contentType("application/json").content(body)).andExpect(status().isOk());
        mvc.perform(put("/api/notes/"+note).session(editor).with(csrf()).contentType("application/json").content(body)).andExpect(status().isConflict());
        mvc.perform(get("/api/notes").session(admin)).andExpect(content().json("[]"));
    }
    @Test void concurrentApprovalHasOneWinner()throws Exception{
        long document=upload();transition(editor,document,0,"submit",200);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
            var actions=List.<java.util.concurrent.Callable<Integer>>of(()->{try{content.transition("owner",document,1,"approve");return 200;}catch(ApiException e){return e.status;}},()->{try{content.transition("owner",document,1,"approve");return 200;}catch(ApiException e){return e.status;}});
            var outcomes=executor.invokeAll(actions).stream().map(f->{try{return f.get();}catch(Exception e){throw new RuntimeException(e);}}).sorted().toList();
            assertEquals(List.of(200,409),outcomes);
        }
        assertEquals(1L,jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE action='DOCUMENT_APPROVE' AND resource_id=?",Long.class,String.valueOf(document)));
    }
    @Test void auditIsRestrictedAndContainsNoContent()throws Exception{
        upload();mvc.perform(get("/api/admin/audit").session(reader)).andExpect(status().isForbidden());
        mvc.perform(get("/api/admin/audit").session(admin)).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("上海住宿"))));
    }

    long libraryVersion() {
        return jdbc.queryForObject("SELECT version FROM knowledge_library WHERE id=?", Long.class, library);
    }

    void lifecycle(String action, int expected) throws Exception {
        mvc.perform(post("/api/libraries/" + library + "/lifecycle").session(owner).with(csrf())
            .contentType("application/json").content(mapper.writeValueAsString(Map.of("action", action, "version", libraryVersion()))))
            .andExpect(status().is(expected));
    }

    void setAccess(long document, List<Long> users, long version, int expected) throws Exception {
        mvc.perform(put("/api/documents/" + document + "/access").session(owner).with(csrf())
            .contentType("application/json").content(mapper.writeValueAsString(Map.of("restricted", true, "userIds", users, "version", version))))
            .andExpect(status().is(expected));
    }

    @Test void departmentCyclesAndStaleEditsAreRejected() throws Exception {
        organization.save("admin", null, "ROOT", "总部", null, 0);
        long root = jdbc.queryForObject("SELECT id FROM department WHERE code='ROOT'", Long.class);
        organization.save("admin", null, "CHILD", "研发", root, 0);
        long child = jdbc.queryForObject("SELECT id FROM department WHERE code='CHILD'", Long.class);
        mvc.perform(put("/api/admin/departments/" + root).session(admin).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("code", "ROOT", "name", "总部", "parentId", child, "version", 0))))
            .andExpect(status().isBadRequest());
        organization.save("admin", child, "CHILD", "研发中心", root, 0);
        assertThrows(ApiException.class, () -> organization.save("admin", child, "CHILD", "旧修改", root, 0));
        mvc.perform(get("/api/admin/departments").session(reader)).andExpect(status().isForbidden());
    }

    @Test void concurrentDepartmentMovesCannotCreateCycle() throws Exception {
        organization.save("admin", null, "A", "部门A", null, 0);
        organization.save("admin", null, "B", "部门B", null, 0);
        long a = jdbc.queryForObject("SELECT id FROM department WHERE code='A'", Long.class);
        long b = jdbc.queryForObject("SELECT id FROM department WHERE code='B'", Long.class);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = List.<java.util.concurrent.Callable<Integer>>of(
                () -> { try { organization.save("admin", a, "A", "部门A", b, 0); return 200; } catch (ApiException error) { return error.status; } },
                () -> { try { organization.save("admin", b, "B", "部门B", a, 0); return 200; } catch (ApiException error) { return error.status; } });
            var results = executor.invokeAll(tasks).stream().map(task -> { try { return task.get(); } catch (Exception error) { throw new RuntimeException(error); } }).sorted().toList();
            assertEquals(List.of(200, 400), results);
        }
    }

    @Test void departmentMembershipDoesNotGrantContentAndNonemptyDepartmentCannotBeDeleted() throws Exception {
        organization.save("admin", null, "DEV", "研发部", null, 0);
        long department = jdbc.queryForObject("SELECT id FROM department WHERE code='DEV'", Long.class);
        mvc.perform(put("/api/admin/users/" + id("outsider")).session(admin).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("displayName", "调岗成员", "departmentId", department, "version", 0))))
            .andExpect(status().isOk());
        long document = upload(); publish(document);
        mvc.perform(get("/api/documents/" + document).session(outsider)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/admin/departments/" + department).param("version", "0").session(admin).with(csrf()))
            .andExpect(status().isConflict());
    }

    @Test void forceLogoutRevokesExistingSessionWithoutDisablingAccount() throws Exception {
        mvc.perform(post("/api/admin/users/" + readerId + "/logout").session(admin).with(csrf())).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(reader)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").session(login("reader"))).andExpect(status().isOk());
        assertTrue(jdbc.queryForObject("SELECT enabled FROM app_user WHERE id=?", Boolean.class, readerId));
    }

    @Test void resetPasswordRequiresChangeAndInvalidatesAllOldSessions() throws Exception {
        String temporary = "87654321";
        String replacement = "abcdefgh";
        mvc.perform(post("/api/admin/users/" + readerId + "/password").session(admin).with(csrf())
            .contentType("application/json").content(mapper.writeValueAsString(Map.of("newPassword", temporary))))
            .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").session(reader)).andExpect(status().isUnauthorized());
        var temporarySession = (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf()).param("username", "reader").param("password", temporary))
            .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        mvc.perform(get("/api/auth/me").session(temporarySession)).andExpect(status().isOk()).andExpect(jsonPath("mustChangePassword").value(true));
        mvc.perform(get("/api/libraries").session(temporarySession)).andExpect(status().isForbidden());
        mvc.perform(post("/api/auth/password").session(temporarySession).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("currentPassword", temporary, "newPassword", replacement))))
            .andExpect(status().isOk());
        assertTrue(temporarySession.isInvalid());
        var fresh = (MockHttpSession) mvc.perform(post("/api/auth/login").with(csrf()).param("username", "reader").param("password", replacement))
            .andExpect(status().isOk()).andReturn().getRequest().getSession(false);
        mvc.perform(get("/api/libraries").session(fresh)).andExpect(status().isOk());
        mvc.perform(post("/api/auth/password").session(fresh).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("currentPassword", replacement, "newPassword", PASSWORD))))
            .andExpect(status().isBadRequest());
    }

    @Test void passwordChangesRequireCurrentPasswordAndEnforceLength() throws Exception {
        mvc.perform(post("/api/auth/password").session(reader).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("currentPassword", "wrong", "newPassword", "New-Safe-Password-2026!"))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/password").session(reader).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("currentPassword", PASSWORD, "newPassword", "1234567"))))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/password").session(reader).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("currentPassword", PASSWORD, "newPassword", "字".repeat(25)))))
            .andExpect(status().isBadRequest());
        assertTrue(encoder.matches(PASSWORD, jdbc.queryForObject("SELECT password_hash FROM app_user WHERE id=?", String.class, readerId)));
    }

    @Test void documentAllowlistAppliesToOwnerReaderListingSearchAndDownload() throws Exception {
        long document = upload(); publish(document);
        setAccess(document, List.of(readerId), 2, 200);
        mvc.perform(get("/api/documents/" + document).session(owner)).andExpect(status().isNotFound());
        mvc.perform(get("/api/libraries/" + library + "/documents").session(owner)).andExpect(content().json("[]"));
        mvc.perform(get("/api/search").param("q", "住宿").session(owner)).andExpect(content().json("[]"));
        mvc.perform(post("/api/documents/" + document + "/download").session(owner).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isOk());
        mvc.perform(post("/api/documents/" + document + "/download").session(reader).with(csrf())).andExpect(status().isForbidden());
        mvc.perform(put("/api/libraries/" + library + "/members").session(owner).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("userId", readerId, "role", "READER", "canDownload", true)))).andExpect(status().isOk());
        mvc.perform(post("/api/documents/" + document + "/download").session(reader).with(csrf()))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
            .andExpect(header().string("Content-Length", String.valueOf("上海住宿标准500元/人/天。".getBytes(StandardCharsets.UTF_8).length)))
            .andExpect(header().string("Content-Type", "application/octet-stream"))
            .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.startsWith("attachment;")))
            .andExpect(content().bytes("上海住宿标准500元/人/天。".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void documentAccessChangesRejectOutsidersAndStaleVersions() throws Exception {
        long document = upload(); publish(document);
        setAccess(document, List.of(id("outsider")), 2, 400);
        setAccess(document, List.of(id("owner")), 2, 200);
        setAccess(document, List.of(readerId), 2, 409);
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isNotFound());
        mvc.perform(put("/api/documents/" + document + "/access").session(editor).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("restricted", false, "userIds", List.of(), "version", 3)))).andExpect(status().isNotFound());
    }

    @Test void removingAndReaddingLibraryMemberDoesNotReviveDocumentGrants() throws Exception {
        long document = upload(); publish(document);
        setAccess(document, List.of(id("owner"), readerId), 2, 200);
        mvc.perform(delete("/api/libraries/" + library + "/members/" + readerId).session(owner).with(csrf())).andExpect(status().isOk());
        grant(readerId, "READER");
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isNotFound());
    }

    @Test void archivedLibraryIsReadableAndRejectsWrites() throws Exception {
        long document = upload(); publish(document);
        lifecycle("archive", 200);
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isOk());
        setAccess(document, List.of(id("owner")), 2, 200);
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isNotFound());
        mvc.perform(put("/api/documents/" + document + "/access").session(owner).with(csrf()).contentType("application/json")
            .content("{\"restricted\":false,\"userIds\":[],\"version\":3}")).andExpect(status().isOk());
        mvc.perform(multipart("/api/libraries/" + library + "/documents").file(new MockMultipartFile("file", "new.txt", "text/plain", new byte[]{65})).session(editor).with(csrf()))
            .andExpect(status().isConflict());
        lifecycle("activate", 200);
        upload(editor, "new.txt", new byte[]{65});
    }

    @Test void recycledLibraryBlocksReadsAndRestoresPriorArchiveState() throws Exception {
        long document = upload(); publish(document);
        lifecycle("archive", 200); lifecycle("delete", 200);
        mvc.perform(get("/api/documents/" + document).session(owner)).andExpect(status().isNotFound());
        mvc.perform(get("/api/search").param("q", "住宿").session(reader)).andExpect(content().json("[]"));
        mvc.perform(get("/api/libraries/recycle-bin").session(outsider)).andExpect(content().json("[]"));
        lifecycle("restore", 200);
        assertEquals("ARCHIVED", jdbc.queryForObject("SELECT state FROM knowledge_library WHERE id=?", String.class, library));
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isOk());
    }

    @Test void recycledDocumentKeepsItsAccessRestrictionsAndCapacity() throws Exception {
        long document = upload(); publish(document);
        setAccess(document, List.of(id("owner")), 2, 200);
        long used = jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library);
        mvc.perform(delete("/api/documents/" + document).param("version", "3").session(owner).with(csrf())).andExpect(status().isOk());
        mvc.perform(get("/api/documents/" + document).session(owner)).andExpect(status().isNotFound());
        mvc.perform(post("/api/documents/" + document + "/restore").session(owner).with(csrf()).contentType("application/json").content("{\"version\":4}"))
            .andExpect(status().isOk());
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isNotFound());
        assertEquals(used, jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
    }

    @Test void concurrentUploadsCannotExceedLibraryQuota() throws Exception {
        jdbc.update("UPDATE knowledge_library SET quota_bytes=100 WHERE id=?", library);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = List.<java.util.concurrent.Callable<Integer>>of(
                () -> { try { content.upload("editor", library, "a.txt", "a".repeat(80).getBytes(StandardCharsets.UTF_8)); return 200; } catch (ApiException error) { return error.status; } },
                () -> { try { content.upload("editor", library, "b.txt", "b".repeat(80).getBytes(StandardCharsets.UTF_8)); return 200; } catch (ApiException error) { return error.status; } });
            var results = executor.invokeAll(tasks).stream().map(task -> { try { return task.get(); } catch (Exception error) { throw new RuntimeException(error); } }).sorted().toList();
            assertEquals(List.of(200, 409), results);
        }
        assertEquals(80L, jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?", Long.class, library));
        assertEquals(80L, jdbc.queryForObject("SELECT SUM(byte_size) FROM knowledge_document WHERE library_id=?", Long.class, library));
    }

    @Test void ownerTransferDoesNotBypassDocumentRestrictions() throws Exception {
        long document = upload(); publish(document);
        setAccess(document, List.of(id("owner")), 2, 200);
        mvc.perform(post("/api/libraries/" + library + "/owner").session(owner).with(csrf()).contentType("application/json")
            .content(mapper.writeValueAsString(Map.of("userId", readerId, "version", libraryVersion())))).andExpect(status().isOk());
        mvc.perform(get("/api/documents/" + document).session(reader)).andExpect(status().isNotFound());
        mvc.perform(get("/api/libraries/" + library + "/members").session(owner)).andExpect(status().isForbidden());
        mvc.perform(get("/api/libraries/" + library + "/members").session(reader)).andExpect(status().isOk());
    }

    @Test void noteHistoryIsPrivateAndRestoreCreatesNewVersion() throws Exception {
        long note = resultId(mvc.perform(post("/api/notes").session(editor).with(csrf()).contentType("application/json")
            .content("{\"title\":\"初版\",\"content\":\"原文\",\"version\":0}")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        mvc.perform(put("/api/notes/" + note).session(editor).with(csrf()).contentType("application/json")
            .content("{\"title\":\"新版\",\"content\":\"新内容\",\"version\":0}")).andExpect(status().isOk()).andExpect(jsonPath("version").value(1));
        mvc.perform(get("/api/notes/" + note + "/history").session(outsider)).andExpect(status().isNotFound());
        mvc.perform(post("/api/notes/" + note + "/restore").session(editor).with(csrf()).contentType("application/json")
            .content("{\"currentVersion\":1,\"targetVersion\":0}")).andExpect(status().isOk()).andExpect(jsonPath("version").value(2)).andExpect(jsonPath("content").value("原文"));
        mvc.perform(get("/api/notes/" + note + "/history/1").session(editor)).andExpect(status().isOk()).andExpect(jsonPath("content").value("新内容"));
        assertEquals(3L, jdbc.queryForObject("SELECT COUNT(*) FROM note_revision WHERE note_id=?", Long.class, note));
        mvc.perform(post("/api/notes/" + note + "/restore").session(editor).with(csrf()).contentType("application/json")
            .content("{\"currentVersion\":1,\"targetVersion\":0}")).andExpect(status().isConflict());
    }

    @Test void memberCandidateLookupIsOwnerOnlyAndExcludesDisabledAccounts() throws Exception {
        mvc.perform(get("/api/libraries/" + library + "/member-candidates").session(reader).param("q", "editor"))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/libraries/" + library + "/member-candidates").session(owner).param("q", "editor"))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].userId").value(editorId))
            .andExpect(jsonPath("$[0].password_hash").doesNotExist()).andExpect(jsonPath("$[0].systemRole").doesNotExist());
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?", editorId);
        mvc.perform(get("/api/libraries/" + library + "/member-candidates").session(owner).param("q", "editor"))
            .andExpect(content().json("[]"));
    }

    @Test void expiredRecycleEntriesCannotBeRestoredByStaleRequests() throws Exception {
        long document = upload(); publish(document);
        mvc.perform(delete("/api/documents/" + document).param("version", "2").session(owner).with(csrf())).andExpect(status().isOk());
        jdbc.update("UPDATE knowledge_document SET deleted_at=? WHERE id=?", java.sql.Timestamp.from(java.time.Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)), document);
        mvc.perform(post("/api/documents/" + document + "/restore").session(owner).with(csrf()).contentType("application/json")
            .content("{\"version\":3}")).andExpect(status().isConflict());
        lifecycle("delete", 200);
        jdbc.update("UPDATE knowledge_library SET deleted_at=? WHERE id=?", java.sql.Timestamp.from(java.time.Instant.now().minus(31, java.time.temporal.ChronoUnit.DAYS)), library);
        lifecycle("restore", 409);
        assertEquals("DELETED", jdbc.queryForObject("SELECT state FROM knowledge_library WHERE id=?", String.class, library));
    }

    long fileRevision(long document) throws Exception {
        return revisions.createFile("editor", document, content.read("editor",document).version(),
            new MockMultipartFile("file","新制度.pdf","application/pdf","%PDF-revision-fixture".getBytes(StandardCharsets.UTF_8)),"更新制度");
    }
    cn.zhixu.knowledge.content.RevisionService.Revision revision(long document,long number) {
        return revisions.list("owner",document).stream().filter(item->item.number()==number).findFirst().orElseThrow();
    }
    @Test void parsedFileRevisionRequiresReadyAndIndependentApproval() throws Exception {
        long document=upload(); publish(document); String old=content.read("reader",document).content();
        long number=fileRevision(document); assertEquals("QUEUED",revision(document,number).parseState());
        assertThrows(ApiException.class,()->revisions.transition("editor",document,number,revision(document,number).version(),"submit"));
        var lease=tasks.claim(); assertEquals(number,lease.revisionNumber());
        assertEquals(old,content.read("reader",document).content()); assertEquals("READY",parseState(document));
        tasks.succeed(lease,parsed()); assertEquals("READY",revision(document,number).parseState());
        assertTrue(revisions.preview("editor",document,number).locationsJson().contains("第1页"));
        assertEquals(old,content.read("reader",document).content());
        revisions.transition("editor",document,number,revision(document,number).version(),"submit");
        assertThrows(ApiException.class,()->revisions.transition("editor",document,number,revision(document,number).version(),"approve"));
        revisions.transition("owner",document,number,revision(document,number).version(),"approve");
        assertTrue(content.read("reader",document).content().contains("500"));
        assertEquals(number,content.read("reader",document).contentRevision());
        assertEquals(old,revisions.preview("reader",document,1).content());
    }
    @Test void failedRevisionCanRetryWithoutDoubleCharging() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);
        long used=jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library);
        var lease=tasks.claim();tasks.fail(lease,new cn.zhixu.knowledge.processing.ParserClient.Failure("BAD_FILE","文件损坏",false));
        assertEquals("FAILED",revision(document,number).parseState());
        tasks.retry("editor",lease.id(),revision(document,number).taskVersion());
        tasks.succeed(tasks.claim(),parsed());
        assertEquals("READY",revision(document,number).parseState());
        assertEquals(used,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
        assertEquals(1,content.read("reader",document).contentRevision());
    }
    @Test void cancelledRevisionLeaseCannotOverwriteRetriedResult() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var old=tasks.claim();
        tasks.cancel("editor",old.id(),revision(document,number).taskVersion());
        tasks.retry("editor",old.id(),revision(document,number).taskVersion());var current=tasks.claim();
        tasks.succeed(old,parsed());assertEquals("RUNNING",revision(document,number).parseState());
        tasks.succeed(current,parsed());assertEquals("READY",revision(document,number).parseState());
    }
    @Test void revokedRevisionCannotWriteIntoReplacementCandidate() throws Exception {
        long document=upload();publish(document);long first=fileRevision(document);var old=tasks.claim();
        revisions.transition("editor",document,first,revision(document,first).version(),"cancel");
        long second=fileRevision(document);tasks.succeed(old,parsed());
        assertEquals("CANCELLED",revision(document,first).state());
        assertEquals("QUEUED",revision(document,second).parseState());
        assertThrows(ApiException.class,()->tasks.retry("editor",old.id(),revision(document,first).taskVersion()));
        tasks.succeed(tasks.claim(),parsed());assertEquals("READY",revision(document,second).parseState());
    }
    @Test void archivedRevisionWaitsAndReturnsAttemptBeforeResume() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var lease=tasks.claim();
        governance.lifecycle("owner",library,"archive",libraryVersion());tasks.succeed(lease,parsed());
        assertEquals("QUEUED",revision(document,number).parseState());
        assertEquals(0,jdbc.queryForObject("SELECT attempts FROM document_task WHERE id=?",Integer.class,lease.id()));
        assertNull(tasks.claim());governance.lifecycle("owner",library,"activate",libraryVersion());
        tasks.succeed(tasks.claim(),parsed());assertEquals("READY",revision(document,number).parseState());
    }
    @Test void membershipRevocationPreventsRevisionCallback() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var lease=tasks.claim();
        content.revoke("owner",library,editorId);tasks.succeed(lease,parsed());
        assertEquals("CANCELLED",revision(document,number).parseState());
        assertEquals(1,content.read("reader",document).contentRevision());
    }
    @Test void disabledAuthorPreventsRevisionCallback() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var lease=tasks.claim();
        jdbc.update("UPDATE app_user SET enabled=FALSE WHERE id=?",editorId);tasks.succeed(lease,parsed());
        assertEquals("CANCELLED",revision(document,number).parseState());
        assertTrue(content.read("reader",document).content().contains("上海"));
    }
    @Test void documentRecycleRevokesRevisionLease() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var lease=tasks.claim();
        governance.deleteDocument("owner",document,content.read("owner",document).version());tasks.succeed(lease,parsed());
        assertEquals("CANCELLED",jdbc.queryForObject("SELECT parse_state FROM document_revision WHERE document_id=? AND revision_number=?",String.class,document,number));
        assertFalse(tasks.active(lease));
    }
    @Test void revisionTasksRemainPrivateAndKeepOriginalIdentityAfterPublishing() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var lease=tasks.claim();
        assertTrue(tasks.list("reader").isEmpty());
        assertThrows(ApiException.class,()->revisions.preview("reader",document,number));
        tasks.succeed(lease,parsed());revisions.transition("editor",document,number,revision(document,number).version(),"submit");
        revisions.transition("owner",document,number,revision(document,number).version(),"approve");
        var task=tasks.list("editor").getFirst();assertEquals("新制度.pdf",task.filename());assertEquals(number,task.revisionNumber());
        assertEquals(lease.objectKey(),jdbc.queryForObject("SELECT source_object_key FROM document_task WHERE id=?",String.class,lease.id()));
    }
    @Test void invalidFileRevisionRollsBackObjectsQuotaAndMetadata() throws Exception {
        long document=upload();publish(document);long version=content.read("editor",document).version();
        long used=jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library);
        java.util.Set<java.nio.file.Path> objectsBefore;
        try (var files = java.nio.file.Files.list(storage.path("0".repeat(32)).getParent())) {
            objectsBefore = files.collect(java.util.stream.Collectors.toSet());
        }
        assertThrows(ApiException.class,()->revisions.createFile("editor",document,version,
            new MockMultipartFile("file","伪装.pdf","application/pdf",new byte[]{1,2,3}),""));
        try (var files = java.nio.file.Files.list(storage.path("0".repeat(32)).getParent())) {
            assertEquals(objectsBefore, files.collect(java.util.stream.Collectors.toSet()));
        }
        assertEquals(1,revisions.list("owner",document).size());assertEquals(version,content.read("editor",document).version());
        assertEquals(used,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
    }
    @Test void expiredRevisionLeaseIsReclaimedWithoutAcceptingStaleCallback() throws Exception {
        long document=upload();publish(document);long number=fileRevision(document);var old=tasks.claim();
        jdbc.update("UPDATE document_task SET lease_until=? WHERE id=?",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(1)),old.id());
        var current=tasks.claim();assertNotEquals(old.token(),current.token());
        tasks.succeed(old,parsed());assertEquals("RUNNING",revision(document,number).parseState());
        tasks.succeed(current,parsed());assertEquals("READY",revision(document,number).parseState());
    }
    @Test void concurrentWorkersCannotClaimSameRevision() throws Exception {
        long document=upload();publish(document);fileRevision(document);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var results=executor.invokeAll(List.<java.util.concurrent.Callable<cn.zhixu.knowledge.processing.TaskService.Lease>>of(tasks::claim,tasks::claim));
            assertEquals(1,results.stream().filter(result->{try{return result.get()!=null;}catch(Exception failure){throw new RuntimeException(failure);}}).count());
        }
    }

    long textRevision(long document,String text,boolean publishIt) {
        long number=revisions.create("editor",document,content.read("editor",document).version(),"修订.txt",text.getBytes(StandardCharsets.UTF_8),"原说明");
        if(publishIt) {
            revisions.transition("editor",document,number,revision(document,number).version(),"submit");
            revisions.transition("owner",document,number,revision(document,number).version(),"approve");
        }
        return number;
    }
    @Test void revisionNoteEditIsDraftAuthorOnlyAndPreservesContent() throws Exception {
        long document=upload();publish(document);long number=textRevision(document,"新正文",false);
        assertThrows(ApiException.class,()->revisions.editNote("owner",document,number,0,"越权"));
        assertThrows(ApiException.class,()->revisions.editNote("reader",document,number,0,"越权"));
        revisions.editNote("editor",document,number,0,"修改说明");
        assertEquals("修改说明",revision(document,number).changeNote());
        assertEquals("新正文",revisions.preview("editor",document,number).content());
        assertThrows(ApiException.class,()->revisions.editNote("editor",document,number,0,"旧版本"));
        revisions.transition("editor",document,number,revision(document,number).version(),"submit");
        assertThrows(ApiException.class,()->revisions.editNote("editor",document,number,revision(document,number).version(),"已送审"));
    }
    @Test void revisionNoteEditChecksLengthArchiveAndLatestAcl() throws Exception {
        long document=upload();publish(document);long number=textRevision(document,"新正文",false);
        assertThrows(ApiException.class,()->revisions.editNote("editor",document,number,0,"甲".repeat(501)));
        governance.lifecycle("owner",library,"archive",libraryVersion());
        assertThrows(ApiException.class,()->revisions.editNote("editor",document,number,0,"归档修改"));
        governance.lifecycle("owner",library,"activate",libraryVersion());
        governance.access("owner",document,true,List.of(id("owner")),content.read("owner",document).version());
        assertThrows(ApiException.class,()->revisions.editNote("editor",document,number,0,"已撤权"));
    }
    @Test void retentionPreviewRequiresOwnerAndProtectsCurrentAndUnfinishedRevisions() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);long draft=textRevision(document,"草稿",false);
        assertThrows(ApiException.class,()->revisions.retention("editor",document,1));
        assertThrows(ApiException.class,()->revisions.retention("admin",document,1));
        var plan=revisions.retention("owner",document,1);
        assertEquals(List.of(1L),plan.candidates().stream().map(item->item.number()).toList());
        revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());
        assertEquals(List.of(draft,2L),revisions.list("owner",document).stream().map(item->item.number()).toList());
        assertEquals("第二版",content.read("reader",document).content());
        assertEquals("草稿",revisions.preview("editor",document,draft).content());
    }
    @Test void cleanupTombstoneBlocksHistoryDownloadAndRestoreAndKeepsAudit() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);
        long used=jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library);
        var plan=revisions.retention("owner",document,1);
        revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());
        assertEquals(used-plan.releasedBytes(),jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
        assertEquals(410,assertThrows(ApiException.class,()->revisions.preview("reader",document,1)).status);
        assertEquals(410,assertThrows(ApiException.class,()->revisions.download("owner",document,1,(filename,length)->new java.io.ByteArrayOutputStream())).status);
        assertEquals(410,assertThrows(ApiException.class,()->revisions.restore("editor",document,1,content.read("editor",document).version())).status);
        assertEquals(0L,jdbc.queryForObject("SELECT OCTET_LENGTH(original_data) FROM document_revision WHERE document_id=? AND revision_number=1",Long.class,document));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE action='REVISION_PURGED_V1'",Long.class)>0);
    }
    @Test void cleanupRejectsForgedPreviewAndStaleState() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);
        var plan=revisions.retention("owner",document,1);
        assertThrows(ApiException.class,()->revisions.cleanup("owner",document,plan.documentVersion(),1,List.of()));
        textRevision(document,"未完成草稿",false);
        assertThrows(ApiException.class,()->revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates()));
        assertEquals(3,revisions.list("owner",document).size());
    }
    @Test void repeatCleanupCannotDoubleReleaseCapacityOrReuseVersionNumbers() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);
        var plan=revisions.retention("owner",document,1);revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());
        long used=jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library);
        assertThrows(ApiException.class,()->revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates()));
        var empty=revisions.retention("owner",document,null);assertEquals(1,empty.keepCount());assertTrue(empty.candidates().isEmpty());
        revisions.cleanup("owner",document,empty.documentVersion(),1,empty.candidates());
        assertEquals(used,jdbc.queryForObject("SELECT used_bytes FROM knowledge_library WHERE id=?",Long.class,library));
        assertEquals(3,textRevision(document,"第三版",false));
    }
    @Test void archivedAndRestrictedDocumentsRejectCleanup() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);
        var plan=revisions.retention("owner",document,1);
        governance.lifecycle("owner",library,"archive",libraryVersion());
        assertThrows(ApiException.class,()->revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates()));
        governance.lifecycle("owner",library,"activate",libraryVersion());
        governance.access("owner",document,true,List.of(editorId),content.read("owner",document).version());
        assertThrows(ApiException.class,()->revisions.retention("owner",document,1));
    }
    @Test void concurrentCleanupHasOneWinner() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);var plan=revisions.retention("owner",document,1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Boolean> operation=()->{try{revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());return true;}catch(ApiException failure){return false;}};
            var results=executor.invokeAll(List.of(operation,operation));
            assertNotEquals(results.get(0).get(),results.get(1).get());
        }
    }
    @Test void cleanupAndBackupGuardSerialize() throws Exception {
        long document=upload();publish(document);textRevision(document,"第二版",true);var plan=revisions.retention("owner",document,1);
        var transaction=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
        var started=new java.util.concurrent.CountDownLatch(1);
        try(var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var result=transaction.execute(status->{
                jdbc.queryForObject("SELECT id FROM storage_snapshot_guard WHERE id=1 FOR UPDATE",Integer.class);
                var future=executor.submit(()->{started.countDown();revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());});
                try { assertTrue(started.await(2,java.util.concurrent.TimeUnit.SECONDS));Thread.sleep(150);assertFalse(future.isDone()); } catch(InterruptedException failure){throw new RuntimeException(failure);}
                return future;
            });
            result.get(5,java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(1,revisions.list("owner",document).size());
    }
    @Test void cleanupDetachesProcessedTaskSourcesWithoutDeletingSharedOriginals() throws Exception {
        long document=queued();tasks.succeed(tasks.claim(),parsed());
        long version=content.read("editor",document).version();transition(editor,document,version,"submit",200);transition(owner,document,version+1,"approve",200);
        String key=content.read("editor",document).objectKey();
        textRevision(document,"替换PDF正文",true);
        long restored=revisions.restore("editor",document,1,content.read("editor",document).version());
        revisions.transition("editor",document,restored,revision(document,restored).version(),"submit");
        revisions.transition("owner",document,restored,revision(document,restored).version(),"approve");
        var plan=revisions.retention("owner",document,1);revisions.cleanup("owner",document,plan.documentVersion(),1,plan.candidates());
        assertNull(jdbc.queryForObject("SELECT source_object_key FROM document_task WHERE document_id=? AND revision_number=0",String.class,document));
        assertEquals(key,content.read("reader",document).objectKey());assertTrue(java.nio.file.Files.exists(storage.path(key)));
        assertArrayEquals("%PDF-test-fixture".getBytes(StandardCharsets.UTF_8),downloadOriginal(document));
    }
    @Test void retainedVersionLimitCountsLiveVersionsAndKeepsMonotonicIds() throws Exception {
        long document=upload();publish(document);
        jdbc.update("UPDATE knowledge_document SET content_revision=100 WHERE id=?",document);
        jdbc.update("UPDATE document_revision SET revision_number=100 WHERE document_id=?",document);
        assertEquals(101,textRevision(document,"编号延续",false));
        assertThrows(ApiException.class,()->revisions.retention("owner",document,0));
        assertThrows(ApiException.class,()->revisions.retention("owner",document,101));
    }
}
