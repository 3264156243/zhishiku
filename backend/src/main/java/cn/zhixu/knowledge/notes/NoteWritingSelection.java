package cn.zhixu.knowledge.notes;

import cn.zhixu.knowledge.common.ApiException;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Resolves a selection against the currently readable saved note. No model is involved. */
@Service
public class NoteWritingSelection {
  public enum Operation {
    SUMMARIZE,
    EXPAND,
    REPHRASE,
    TRANSLATE
  }

  public record Validated(
      long version,
      int startUtf16,
      int endUtf16,
      int characters,
      Operation operation,
      String targetLanguage) {}

  private static final int MAX_CHARACTERS = 4_000;
  private static final Set<String> LANGUAGES = Set.of("zh-CN", "en", "ja", "ko", "fr", "de", "es");
  private final NoteService notes;

  public NoteWritingSelection(NoteService notes) {
    this.notes = notes;
  }

  public Validated validate(
      String actor,
      long id,
      long version,
      int start,
      int end,
      Operation operation,
      String targetLanguage) {
    var note = notes.get(actor, id);
    notes.requireUnmasked(actor, note);
    return validateSaved(note, version, start, end, operation, targetLanguage);
  }

  static Validated validateSaved(
      NoteService.Note note,
      long version,
      int start,
      int end,
      Operation operation,
      String targetLanguage) {
    if (note.restricted()) throw ApiException.hidden();
    if (note.version() != version) throw new ApiException(409, "笔记已更新，请重新选择文字");
    if (operation == Operation.TRANSLATE) {
      if (targetLanguage == null || !LANGUAGES.contains(targetLanguage))
        throw new ApiException(400, "请选择受支持的翻译目标语言");
    } else if (targetLanguage != null) {
      throw new ApiException(400, "仅翻译可指定目标语言");
    }

    String content = note.content();
    if (start < 0
        || end <= start
        || end > content.length()
        || splitsSurrogatePair(content, start)
        || splitsSurrogatePair(content, end)) throw new ApiException(400, "选区无效，请重新选择文字");
    int size = content.codePointCount(start, end);
    if (size > MAX_CHARACTERS) throw new ApiException(400, "选区最多 4000 个字符");
    String selected = content.substring(start, end);
    if (selected
        .codePoints()
        .allMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp)))
      throw new ApiException(400, "请选择包含文字的选区");
    return new Validated(version, start, end, size, operation, targetLanguage);
  }

  private static boolean splitsSurrogatePair(String content, int offset) {
    return offset > 0
        && offset < content.length()
        && Character.isHighSurrogate(content.charAt(offset - 1))
        && Character.isLowSurrogate(content.charAt(offset));
  }
}
