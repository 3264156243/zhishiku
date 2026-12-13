package cn.zhixu.knowledge.security;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.identity.AccountService;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Projection only. Never write the masked text back into evidence or the search index. */
@Service
public class SensitiveOutput {
  private static final Pattern PHONE = Pattern.compile("(?<![0-9])1[3-9][0-9]{9}(?![0-9])");
  private static final Pattern ID =
      Pattern.compile(
          "(?<![0-9])[1-9][0-9]{5}(?:19|20)[0-9]{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12][0-9]|3[01])[0-9]{3}[0-9Xx](?![0-9])");
  private final AccountService accounts;
  private final AuditService audit;
  private final boolean enabled, phone, identity, exemptAdmin;
  private final List<String> terms;
  private final String revision;

  public SensitiveOutput(
      AccountService accounts,
      AuditService audit,
      @Value("${knowledge.mask.enabled:false}") boolean enabled,
      @Value("${knowledge.mask.phone:true}") boolean phone,
      @Value("${knowledge.mask.identity:true}") boolean identity,
      @Value("${knowledge.mask.exempt-admin:false}") boolean exemptAdmin,
      @Value("${knowledge.mask.terms:}") String words,
      @Value("${knowledge.mask.revision:1}") int revision) {
    this.accounts = accounts;
    this.audit = audit;
    this.enabled = enabled;
    this.phone = phone;
    this.identity = identity;
    this.exemptAdmin = exemptAdmin;
    this.revision = "v" + revision;
    terms =
        Arrays.stream(words.split("\\|", -1))
            .map(String::strip)
            .filter(s -> !s.isEmpty())
            .distinct()
            .toList();
    if (revision < 1
        || terms.size() > 50
        || terms.stream().anyMatch(t -> t.length() > 64)
        || enabled && !identity && !phone && terms.isEmpty())
      throw new IllegalArgumentException("Invalid output masking policy");
  }

  public boolean enabled() {
    return enabled;
  }

  public void requireOriginal(String actor) {
    if (projection(actor).restricted())
      throw new cn.zhixu.knowledge.common.ApiException(403, "当前脱敏策略禁止查看或下载原件，请查看提取文本。");
  }

  public Projection projection(String actor) {
    boolean restricted =
        enabled && !(accounts.require(actor).systemRole().equals("ADMIN") && exemptAdmin);
    return new Projection(actor, restricted);
  }

  public final class Projection {
    private final String actor;
    private final boolean restricted;
    private boolean phoneHit, idHit, wordHit;

    private Projection(String actor, boolean restricted) {
      this.actor = actor;
      this.restricted = restricted;
    }

    public boolean restricted() {
      return restricted;
    }

    public String mask(String value) {
      if (!restricted || value == null || value.isEmpty()) return value;
      BitSet hidden = new BitSet();
      if (phone) phoneHit |= mark(PHONE, value, hidden, 3, 4);
      if (identity) idHit |= mark(ID, value, hidden, 3, 2);
      for (String term : terms) {
        for (int i = value.indexOf(term); i >= 0; i = value.indexOf(term, i + 1)) {
          hidden.set(i, i + term.length());
          wordHit = true;
        }
      }
      if (hidden.isEmpty()) return value;
      char[] chars = value.toCharArray();
      for (int i = hidden.nextSetBit(0); i >= 0; i = hidden.nextSetBit(i + 1)) chars[i] = '＊';
      return new String(chars);
    }

    public void record(String channel) {
      if (phoneHit || idHit || wordHit)
        audit.record(
            actor,
            "SENSITIVE_OUTPUT_MASKED",
            channel,
            revision
                + (phoneHit ? ":PHONE" : "")
                + (idHit ? ":ID" : "")
                + (wordHit ? ":TERM" : ""));
    }
  }

  private static boolean mark(Pattern pattern, String value, BitSet hidden, int left, int right) {
    var matcher = pattern.matcher(value);
    boolean hit = false;
    while (matcher.find()) {
      hit = true;
      hidden.set(matcher.start() + left, matcher.end() - right);
    }
    return hit;
  }
}
