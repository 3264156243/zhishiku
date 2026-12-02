import Markdown from "react-markdown";
import remarkGfm from "remark-gfm";

function safeLink(href?: string) {
  if (!href || /[\u0000-\u0020\u007F]/.test(href)) return false;
  try {
    const url = new URL(href);
    return ["https:", "http:", "mailto:"].includes(url.protocol);
  } catch {
    return false;
  }
}

export default function MarkdownPreview({ content, label = "笔记排版预览" }: { content: string; label?: string }) {
  return (
    <article className="note-markdown-preview" aria-label={label}>
      {content.trim() ? (
        <Markdown
          remarkPlugins={[remarkGfm]}
          components={{
            a: ({ href, children }) =>
              safeLink(href) ? (
                <a
                  href={href}
                  target="_blank"
                  rel="noopener noreferrer"
                  referrerPolicy="no-referrer"
                >
                  {children}
                </a>
              ) : (
                <span>{children}</span>
              ),
            img: ({ alt }) => (
              <span className="note-image-placeholder">
                图片引用{alt ? `（${alt}）` : ""}
              </span>
            ),
            table: ({ children }) => (
              <div className="note-table-scroll">
                <table>{children}</table>
              </div>
            ),
          }}
        >
          {content}
        </Markdown>
      ) : (
        <p className="note-preview-empty">输入正文后可查看排版。</p>
      )}
    </article>
  );
}
