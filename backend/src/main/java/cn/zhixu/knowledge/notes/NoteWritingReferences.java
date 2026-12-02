package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.notes.NoteWritingProvenance.Source;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class NoteWritingReferences {
  public record Request(long documentId, long version) {}

  public record Preview(long documentId, long version, String title, String excerpt) {}

  record Resolved(Source source, Preview preview) {}

  public static final int MAX_REFERENCES = 3;
  private static final int MAX_EXCERPT = 800;
  private final JdbcTemplate jdbc;
  private final NoteWritingProvenance provenance;
  private final Set<Long> approvedLibraries;

  public NoteWritingReferences(
      JdbcTemplate jdbc,
      NoteWritingProvenance provenance,
      @Value("${knowledge.writing.approved-library-ids:}") String libraryIds) {
    this.jdbc = jdbc;
    this.provenance = provenance;
    this.approvedLibraries = parseLibraries(libraryIds);
  }

  public boolean enabled() {
    return !approvedLibraries.isEmpty();
  }

  int configuredLibraryCount() {
    return approvedLibraries.size();
  }

  boolean approved(List<Source> sources) {
    for (var source : sources) {
      if (!approvedLibraries.contains(source.libraryId())) return false;
      var inherited =
          jdbc.queryForList(
              """
              SELECT source_library_id FROM document_provenance_library WHERE document_id=?
              UNION
              SELECT source_library_id FROM document_provenance_source WHERE document_id=?
              """,
              Long.class,
              source.documentId(),
              source.documentId());
      if (!approvedLibraries.containsAll(inherited)) return false;
    }
    return true;
  }

  void requireApproved(List<Source> sources) {
    if (!approved(sources)) throw ApiException.hidden();
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Resolved> resolve(String actor, List<Request> requests) {
    if (requests.isEmpty()) return List.of();
    if (!enabled()) throw new ApiException(403, "当前写作模型未批准使用知识库参考资料");
    if (requests.size() > MAX_REFERENCES) throw new ApiException(400, "最多选择三份参考资料");
    var seen = new HashSet<Long>();
    var sources = new ArrayList<Source>();
    for (var request : requests) {
      if (request.documentId() < 1 || request.version() < 0 || !seen.add(request.documentId()))
        throw new ApiException(400, "参考资料或版本无效，且同一资料只可选择一次");
      var scope =
          jdbc.queryForList(
              "SELECT library_id FROM knowledge_document WHERE id=? AND version=?",
              Long.class,
              request.documentId(),
              request.version());
      if (scope.isEmpty() || !approvedLibraries.contains(scope.getFirst()))
        throw ApiException.hidden();
      sources.add(new Source(scope.getFirst(), request.documentId(), request.version()));
    }
    provenance.lockLibraries(sources);
    requireApproved(sources);
    provenance.requireSources(actor, sources);
    var previews = sources.stream().map(this::excerpt).toList();
    provenance.requireSources(actor, sources);
    return previews;
  }

  private Resolved excerpt(Source source) {
    var matches =
        jdbc.query(
            """
            SELECT d.title,COALESCE(
              (SELECT LEFT(t.content,1602) FROM document_text_chunk t
                WHERE t.document_id=d.id AND t.content_kind='BODY'
                ORDER BY t.chunk_number LIMIT 1),LEFT(d.content,1602))
            FROM knowledge_document d WHERE d.id=? AND d.version=? AND d.library_id=?
            """,
            (row, index) ->
                new Preview(
                    source.documentId(),
                    source.version(),
                    row.getString(1),
                    bounded(row.getString(2))),
            source.documentId(),
            source.version(),
            source.libraryId());
    if (matches.isEmpty()) throw ApiException.hidden();
    return new Resolved(source, matches.getFirst());
  }

  private static String bounded(String raw) {
    if (raw == null) throw new ApiException(422, "资料暂无可用于写作的文字");
    String text = raw.strip();
    if (!text.isEmpty() && Character.isHighSurrogate(text.charAt(text.length() - 1)))
      text = text.substring(0, text.length() - 1);
    if (text.isBlank()) throw new ApiException(422, "资料暂无可用于写作的文字");
    return text.substring(
        0,
        text.offsetByCodePoints(0, Math.min(MAX_EXCERPT, text.codePointCount(0, text.length()))));
  }

  private static Set<Long> parseLibraries(String value) {
    if (value.isBlank()) return Set.of();
    var parsed = new HashSet<Long>();
    try {
      for (String item : value.split(",", -1)) {
        long id = Long.parseLong(item.strip());
        if (id <= 0 || !parsed.add(id)) throw new NumberFormatException();
      }
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("Invalid writing reference library configuration");
    }
    return Set.copyOf(parsed);
  }
}
