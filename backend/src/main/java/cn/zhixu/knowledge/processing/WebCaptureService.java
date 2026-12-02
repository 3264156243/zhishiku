package cn.zhixu.knowledge.processing;

import cn.zhixu.knowledge.audit.AuditService;
import cn.zhixu.knowledge.common.ApiException;
import cn.zhixu.knowledge.content.ContentRepository;
import cn.zhixu.knowledge.content.ContentService;
import cn.zhixu.knowledge.identity.AccountService;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Semaphore;
import javax.swing.text.MutableAttributeSet;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.parser.ParserDelegator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class WebCaptureService {
  public record Capability(boolean enabled) {}

  public record Result(
      long documentId,
      String title,
      String source,
      String finalUrl,
      Instant capturedAt,
      boolean replayed) {}

  private final WebCapturePolicy policy;
  private final WebPageClient client;
  private final ContentRepository repository;
  private final ContentService content;
  private final AccountService accounts;
  private final JdbcTemplate jdbc;
  private final AuditService audit;
  private final Clock clock;
  private final TransactionTemplate transaction;
  private final Semaphore running = new Semaphore(2);
  private final WebCaptureRequests requests;

  public WebCaptureService(
      WebCapturePolicy policy,
      WebPageClient client,
      ContentRepository repository,
      ContentService content,
      AccountService accounts,
      JdbcTemplate jdbc,
      AuditService audit,
      Clock clock,
      PlatformTransactionManager manager) {
    this.policy = policy;
    this.client = client;
    this.repository = repository;
    this.content = content;
    this.accounts = accounts;
    this.jdbc = jdbc;
    this.audit = audit;
    this.clock = clock;
    requests = new WebCaptureRequests(jdbc, content);
    transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(
        org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  private void authorized(String actor, long library) {
    repository.lock(library);
    var account = accounts.require(actor);
    if (account.mustChangePassword() || !repository.has(library, account.id(), "EDIT"))
      throw ApiException.forbidden();
    repository.requireWritable(library);
  }

  public Capability capability(String actor, long library) {
    return transaction.execute(
        status -> {
          authorized(actor, library);
          return new Capability(policy.enabled());
        });
  }

  public Result capture(String actor, long library, String source) {
    return capture(actor, library, source, null);
  }

  private record Started(
      WebCapturePolicy.Snapshot configuration, URI target, WebCaptureRequests.Claim claim) {}

  public Result capture(String actor, long library, String source, String requestId) {
    String key = WebCaptureRequests.key(requestId);
    if (source == null || source.isBlank() || source.length() > 512)
      throw new ApiException(400, "请输入最多 512 个字符的网页链接");
    final String url = source.strip();
    var started =
        transaction.execute(
            status -> {
              var current = policy.snapshot(true);
              authorized(actor, library);
              var claim = requests.begin(actor, accounts.require(actor).id(), library, key, url);
              return new Started(
                  current, claim.replay() == null ? policy.target(url, current) : null, claim);
            });
    if (started.claim().replay() != null) return started.claim().replay();
    var configuration = started.configuration();
    URI target = started.target();
    boolean acquired = running.tryAcquire();
    try {
      if (!acquired) throw new ApiException(429, "当前网页采集较多，请稍后重试");
      long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
      String html = null;
      for (int hop = 0; hop <= 3; hop++) {
        policy.requireCurrent(configuration, false);
        WebPageClient.remaining(deadline);
        var addresses = client.resolve(target.getHost(), deadline);
        policy.requirePublic(addresses);
        policy.requireCurrent(configuration, false);
        WebPageClient.remaining(deadline);
        var response = client.get(target, addresses, deadline);
        WebPageClient.remaining(deadline);
        if (Set.of(301, 302, 303, 307, 308).contains(response.status())) {
          if (response.location() == null || hop == 3) throw new ApiException(422, "网页重定向过多或缺少地址");
          target = policy.target(target.resolve(response.location()).toString(), configuration);
        } else {
          if (response.status() != 200) throw new ApiException(502, "网页站点未返回可采集内容");
          html = response.text();
          break;
        }
      }
      var extracted = extract(html);
      WebPageClient.remaining(deadline);
      Instant capturedAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
      String finalUrl = target.toString();
      String body =
          extracted.title()
              + "\n\n原始链接 "
              + url
              + "\n最终链接 "
              + finalUrl
              + "\n采集时间 "
              + capturedAt
              + "\n\n"
              + extracted.body();
      byte[] snapshot = body.getBytes(StandardCharsets.UTF_8);
      return transaction.execute(
          status -> {
            policy.requireCurrent(configuration, true);
            authorized(actor, library);
            requests.requireActive(started.claim());
            WebPageClient.remaining(deadline);
            long id = content.upload(actor, library, extracted.title() + ".txt", snapshot);
            jdbc.update(
                "INSERT INTO document_metadata(document_id,source,updated_at) VALUES (?,?,?)",
                id,
                url,
                java.sql.Timestamp.from(capturedAt));
            audit.record(actor, "WEB_PAGE_CAPTURED", "DOCUMENT", id);
            var result = new Result(id, extracted.title(), url, finalUrl, capturedAt, false);
            requests.complete(started.claim(), result);
            return result;
          });
    } catch (IOException error) {
      throw new ApiException(502, "网页连接或内容读取失败，请检查链接后重试");
    } catch (IllegalArgumentException error) {
      throw new ApiException(422, "网页地址或内容无法识别");
    } finally {
      try {
        transaction.executeWithoutResult(status -> requests.fail(started.claim()));
      } catch (RuntimeException ignored) {
        // A lost failure update is recoverable through the persisted lease expiry.
      }
      if (acquired) running.release();
    }
  }

  private record Extracted(String title, String body) {}

  static Extracted extract(String html) throws IOException {
    var title = new StringBuilder();
    var body = new StringBuilder();
    new ParserDelegator()
        .parse(
            new StringReader(html),
            new HTMLEditorKit.ParserCallback() {
              boolean inTitle;
              boolean inBody;
              int ignored;

              public void handleStartTag(
                  HTML.Tag tag, MutableAttributeSet attributes, int position) {
                if (tag == HTML.Tag.TITLE) inTitle = true;
                if (tag == HTML.Tag.BODY) inBody = true;
                if (tag == HTML.Tag.SCRIPT || tag == HTML.Tag.STYLE) ignored++;
                if (tag.isBlock() && inBody) body.append('\n');
              }

              public void handleEndTag(HTML.Tag tag, int position) {
                if (tag == HTML.Tag.TITLE) inTitle = false;
                if (tag == HTML.Tag.SCRIPT || tag == HTML.Tag.STYLE)
                  ignored = Math.max(0, ignored - 1);
                if (tag.isBlock() && inBody) body.append('\n');
                if (tag == HTML.Tag.BODY) inBody = false;
              }

              public void handleText(char[] data, int position) {
                if (inTitle) title.append(data);
                else if (inBody && ignored == 0) body.append(data).append(' ');
              }
            },
            true);
    String cleanTitle = title.toString().replaceAll("[\\p{Cntrl}\\\\/:*?\"<>|]", " ").strip();
    if (cleanTitle.isBlank()) cleanTitle = "网页正文快照";
    int titlePoints = cleanTitle.codePointCount(0, cleanTitle.length());
    cleanTitle =
        cleanTitle.substring(0, cleanTitle.offsetByCodePoints(0, Math.min(100, titlePoints)));
    String text = body.toString().strip();
    if (text.isBlank()) throw new ApiException(422, "网页未提取到正文，可能需要登录或执行脚本");
    return new Extracted(cleanTitle, text);
  }
}
