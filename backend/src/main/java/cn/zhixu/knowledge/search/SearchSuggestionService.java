package cn.zhixu.knowledge.search;

import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.DocumentAccessSql;
import cn.zhixu.knowledge.content.DocumentValiditySql;
import cn.zhixu.knowledge.content.LibraryMembershipSql;
import cn.zhixu.knowledge.identity.AccountService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Title-only assistance. It never reads a body, performs MATCH, calls a model or records a search.
 */
@Service
public class SearchSuggestionService {
  public record Choice(String query, String kind) {}

  private final JdbcTemplate jdbc;
  private final ContentRepository content;
  private final AccountService accounts;
  private final Clock clock;

  public SearchSuggestionService(
      JdbcTemplate jdbc, ContentRepository content, AccountService accounts, Clock clock) {
    this.jdbc = jdbc;
    this.content = content;
    this.accounts = accounts;
    this.clock = clock;
  }

  private long user(String actor) {
    var account = accounts.require(actor);
    if (account.mustChangePassword()) throw ApiException.forbidden();
    return account.id();
  }

  private List<Long> scope(String actor, List<Long> selected) {
    long user = user(actor);
    if (selected != null
        && (selected.isEmpty()
            || selected.size() > 100
            || selected.stream().anyMatch(id -> id == null || id < 1)
            || selected.stream().distinct().count() != selected.size()))
      throw new ApiException(400, "请选择有效的知识库范围，最多100个");
    var readable = content.accessibleLibraryIds(user, null);
    if (selected != null && !readable.containsAll(selected)) throw ApiException.hidden();
    var libraries = (selected == null ? readable : selected).stream().sorted().toList();
    if (libraries.size() > 100) throw new ApiException(400, "请选择最多100个知识库后查看建议");
    for (long id : libraries) {
      content.lock(id);
      content.role(id, user);
    }
    user(actor);
    return libraries;
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public List<Choice> suggestions(String actor, String input, List<Long> selected) {
    String term = input == null ? "" : input.strip();
    if (term.codePointCount(0, term.length()) > 256
        || term.codePoints()
            .anyMatch(cp -> Character.isISOControl(cp) || cp >= 0xd800 && cp <= 0xdfff))
      throw new ApiException(400, "搜索词最多256个字符，且不能包含控制字符");
    var libraries = scope(actor, selected);
    if (term.isEmpty() || libraries.isEmpty()) return List.of();
    var direct = titles(actor, libraries, term, null, 25);
    String kind = "TITLE";
    List<String> chosen = new ArrayList<>(new LinkedHashSet<>(direct)).stream().limit(5).toList();
    if (chosen.isEmpty() && term.codePointCount(0, term.length()) <= 32) {
      var candidates = titles(actor, libraries, null, null, 201);
      // Do not silently recommend from a truncated dictionary or disclose the dictionary size.
      if (candidates.size() <= 200) {
        chosen =
            candidates.stream()
                .filter(title -> TitleSuggestionMatcher.similar(term, title))
                .distinct()
                .limit(5)
                .toList();
        kind = "SIMILAR_TITLE";
      }
    }
    if (chosen.isEmpty()) {
      for (long library : libraries) content.role(library, user(actor));
      user(actor);
      return List.of();
    }
    for (long library : libraries) content.role(library, user(actor));
    // Sources/temporary permissions/validity may change without editing a title. Re-read only
    // the selected titles under the full current authorization predicate before returning.
    var current = new HashSet<>(titles(actor, libraries, null, chosen, 201));
    String selectedKind = kind;
    var result =
        chosen.stream()
            .filter(current::contains)
            .map(title -> new Choice(title, selectedKind))
            .toList();
    user(actor);
    return result;
  }

  private List<String> titles(
      String actor, List<Long> libraries, String contains, List<String> selected, int limit) {
    long user = user(actor);
    var args = new ArrayList<Object>(libraries);
    args.add(user);
    args.add(user);
    args.addAll(libraries);
    var snapshot = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    for (int i = 0; i < 4; i++) args.add(snapshot);
    String extra = "";
    if (contains != null) {
      extra = " AND LOWER(d.title) LIKE ? ESCAPE '!'";
      args.add(
          "%"
              + contains
                  .toLowerCase(Locale.ROOT)
                  .replace("!", "!!")
                  .replace("%", "!%")
                  .replace("_", "!_")
              + "%");
    }
    if (selected != null) {
      extra +=
          " AND d.title IN (" + String.join(",", Collections.nCopies(selected.size(), "?")) + ")";
      args.addAll(selected);
    }
    args.add(limit);
    return jdbc.query(
        DocumentValiditySql.forLibraries(libraries.size())
            + "SELECT d.title FROM knowledge_document d JOIN knowledge_library l ON"
            + " l.id=d.library_id JOIN "
            + LibraryMembershipSql.FOR_USER
            + " m ON m.library_id=l.id LEFT JOIN document_metadata dm ON dm.document_id=d.id WHERE"
            + " l.state<>'DELETED' AND d.deleted_at IS NULL AND d.status='PUBLISHED' AND"
            + " d.parse_state='READY' AND l.id IN ("
            + String.join(",", Collections.nCopies(libraries.size(), "?"))
            + ")"
            + " AND "
            + DocumentAccessSql.allowed("d", "m.user_id")
            + " AND "
            + DocumentValiditySql.active("d", "dm", "?")
            + extra
            + " ORDER BY LOWER(d.title),d.title,d.id LIMIT ?",
        (row, index) -> row.getString(1),
        args.toArray());
  }
}
