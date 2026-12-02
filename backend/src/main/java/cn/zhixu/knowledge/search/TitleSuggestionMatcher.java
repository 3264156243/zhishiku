package cn.zhixu.knowledge.search;

import java.util.Locale;

/** Local, bounded spelling similarity over Unicode code points, never a semantic score. */
public final class TitleSuggestionMatcher {
  private TitleSuggestionMatcher() {}

  public static boolean similar(String input, String title) {
    int[] query = input.toLowerCase(Locale.ROOT).codePoints().toArray();
    int[] text = title.toLowerCase(Locale.ROOT).codePoints().limit(400).toArray();
    if (query.length < 2
        || query.length > 32
        || input.codePoints().filter(Character::isLetterOrDigit).count() < 2) return false;
    for (int start = 0; start < text.length; start++) {
      // Two-character probes need an intact first character and equal-length comparison.
      // A single shared character is not enough to recommend an unrelated document title.
      if (query.length == 2 && query[0] != text[start]) continue;
      for (int length = Math.max(2, query.length - 1);
          length <= query.length + 1 && start + length <= text.length;
          length++) {
        if (query.length == 2 && length != 2) continue;
        if (withinOneEdit(query, text, start, length)) return true;
      }
    }
    return false;
  }

  private static boolean withinOneEdit(int[] query, int[] text, int start, int length) {
    int a = 0, b = 0, edits = 0;
    while (a < query.length && b < length) {
      if (query[a] == text[start + b]) {
        a++;
        b++;
        continue;
      }
      if (++edits > 1) return false;
      if (query.length == length) {
        if (a + 1 < query.length
            && b + 1 < length
            && query[a] == text[start + b + 1]
            && query[a + 1] == text[start + b]) {
          a += 2;
          b += 2;
        } else {
          a++;
          b++;
        }
      } else if (query.length > length) {
        a++;
      } else {
        b++;
      }
    }
    return edits + (query.length - a) + (length - b) <= 1;
  }
}
