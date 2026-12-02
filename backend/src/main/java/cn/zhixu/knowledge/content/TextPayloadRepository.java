package cn.zhixu.knowledge.content;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Keeps each SQL parameter bounded while preserving exact text and cross-boundary search. */
@Repository
public class TextPayloadRepository {
  private static final int CHUNK_CODE_POINTS = 65536;
  private final JdbcTemplate jdbc;

  public TextPayloadRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public String save(long document, Long revision, String kind, String text) {
    if (text == null) return null;
    delete(document, revision, kind);
    int total = text.codePointCount(0, text.length());
    if (total <= CHUNK_CODE_POINTS) return text;
    int start = 0;
    int number = 0;
    int processed = 0;
    while (start < text.length()) {
      int count = Math.min(total - processed, CHUNK_CODE_POINTS);
      int end = text.offsetByCodePoints(start, count);
      int overlap =
          kind.equals("BODY") ? text.offsetByCodePoints(start, -Math.min(255, processed)) : start;
      String part = text.substring(start, end);
      String search = kind.equals("BODY") ? text.substring(overlap, end) : null;
      if (revision == null) {
        jdbc.update(
            "INSERT INTO"
                + " document_text_chunk(document_id,content_kind,chunk_number,content,search_text)"
                + " VALUES (?,?,?,?,?)",
            document,
            kind,
            number,
            part,
            search);
      } else {
        jdbc.update(
            "INSERT INTO"
                + " revision_text_chunk(document_id,revision_number,content_kind,chunk_number,content,search_text)"
                + " VALUES (?,?,?,?,?,?)",
            document,
            revision,
            kind,
            number,
            part,
            search);
      }
      start = end;
      processed += count;
      number++;
    }
    return "";
  }

  private void delete(long document, Long revision, String kind) {
    if (revision == null)
      jdbc.update(
          "DELETE FROM document_text_chunk WHERE document_id=? AND content_kind=?", document, kind);
    else
      jdbc.update(
          "DELETE FROM revision_text_chunk WHERE document_id=? AND revision_number=? AND"
              + " content_kind=?",
          document,
          revision,
          kind);
  }

  public String read(long document, Long revision, String kind, String inline) {
    if (inline == null || !inline.isEmpty()) return inline;
    List<String> parts =
        revision == null
            ? jdbc.query(
                "SELECT content FROM document_text_chunk WHERE document_id=? AND content_kind=?"
                    + " ORDER BY chunk_number",
                (row, index) -> row.getString(1),
                document,
                kind)
            : jdbc.query(
                "SELECT content FROM revision_text_chunk WHERE document_id=? AND revision_number=?"
                    + " AND content_kind=? ORDER BY chunk_number",
                (row, index) -> row.getString(1),
                document,
                revision,
                kind);
    return String.join("", parts);
  }

  public void capture(long document, long revision) {
    jdbc.update(
        "INSERT INTO"
            + " revision_text_chunk(document_id,revision_number,content_kind,chunk_number,content,search_text)"
            + " SELECT document_id,?,content_kind,chunk_number,content,search_text FROM"
            + " document_text_chunk WHERE document_id=?",
        revision,
        document);
  }

  public void copy(long document, long source, long target) {
    jdbc.update(
        "INSERT INTO"
            + " revision_text_chunk(document_id,revision_number,content_kind,chunk_number,content,search_text)"
            + " SELECT document_id,?,content_kind,chunk_number,content,search_text FROM"
            + " revision_text_chunk WHERE document_id=? AND revision_number=?",
        target,
        document,
        source);
  }

  public void publish(long document, long revision) {
    jdbc.update("DELETE FROM document_text_chunk WHERE document_id=?", document);
    jdbc.update(
        "INSERT INTO document_text_chunk(document_id,content_kind,chunk_number,content,search_text)"
            + " SELECT document_id,content_kind,chunk_number,content,search_text FROM"
            + " revision_text_chunk WHERE document_id=? AND revision_number=?",
        document,
        revision);
  }
}
