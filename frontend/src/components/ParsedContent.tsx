import { Alert, App, Button, Empty, Segmented, Space, Tag } from "antd";
import type { CitationLocation, Document } from "../api";
import { originalDocumentBlob } from "../api";
import { parseStates } from "../labels";
import { useEffect, useMemo, useRef, useState } from "react";
import { ExtractedText, extractedText, parseTextSegments } from "../reading/ExtractedText";

function array<T>(value?: string): T[] {
  if (!value) return [];
  try {
    const parsed = JSON.parse(value);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

export default function ParsedContent({
  document,
  canDownload,
  citation,
  onCopy,
}: {
  document: Document;
  canDownload: boolean;
  citation?: CitationLocation;
  onCopy?: () => Promise<void>;
}) {
  const segments = useMemo(() => parseTextSegments(document.locationsJson), [document.locationsJson]);
  const warnings = array<string>(document.warningsJson);
  const { message } = App.useApp();
  const [original, setOriginal] = useState<string>();
  const [error, setError] = useState("");
  const [loading, setLoading] = useState(false);
  const mounted = useRef(true);
  const highlight = useRef<HTMLElement>(null);
  const target =
    citation?.contentRevision === document.contentRevision
      ? citation
      : undefined;
  const hasOcr = segments.some(segment => typeof segment?.confidence === "number");
  const [textMode, setTextMode] = useState<"plain" | "lines">();
  const view = textMode ?? (target ? "lines" : "plain");
  useEffect(() => {
    const frame = requestAnimationFrame(() => {
      highlight.current?.focus({ preventScroll: true });
      highlight.current?.scrollIntoView({ block: "center" });
    });
    return () => cancelAnimationFrame(frame);
  }, [target, original, view]);
  function textWithCitation(text: string, segmentIndex: number | null) {
    if (
      !target ||
      target.segmentIndex !== segmentIndex ||
      target.start < 0 ||
      target.end <= target.start ||
      target.end > text.length
    )
      return text;
    return (
      <>
        {text.slice(0, target.start)}
        <mark
          ref={highlight}
          tabIndex={-1}
          className="citation-highlight"
          data-citation-highlight="true"
          aria-label="引用摘录"
        >
          {text.slice(target.start, target.end)}
        </mark>
        {text.slice(target.end)}
      </>
    );
  }
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
    };
  }, []);
  useEffect(() => {
    if (!original) return;
    return () => URL.revokeObjectURL(original);
  }, [original]);
  useEffect(() => {
    setOriginal(undefined);
    setError("");
    setTextMode(undefined);
  }, [document.id]);
  const previewable = ["application/pdf", "image/png", "image/jpeg"].includes(
    document.mediaType ?? "",
  );
  async function preview() {
    setLoading(true);
    setError("");
    try {
      const blob = await originalDocumentBlob(
        document.id,
        target?.contentRevision,
      );
      if (!mounted.current) return;
      setOriginal(
        URL.createObjectURL(new Blob([blob], { type: document.mediaType })),
      );
    } catch (failure) {
      if (mounted.current) setError((failure as Error).message);
    } finally {
      if (mounted.current) setLoading(false);
    }
  }
  async function copyText() {
    if (onCopy) { await onCopy(); return; }
    try {
      await navigator.clipboard.writeText(extractedText(segments, document.content ?? ""));
      message.success("已复制提取文字");
    } catch {
      message.info("浏览器无法自动复制，请在纯文本中选中文字后复制");
      setTextMode("plain");
    }
  }
  return (
    <>
      {document.parseState !== "READY" && (
        <Alert
          type={document.parseState === "FAILED" ? "error" : "info"}
          showIcon
          message={`资料${parseStates[document.parseState ?? "READY"] ?? "处理中"}`}
          description="处理完成后可阅读提取内容并提交审核，可在处理任务中查看进展。"
        />
      )}
      {warnings.map((warning, index) => (
        <Alert
          key={index}
          type="warning"
          showIcon
          message={warning}
          className="content-alert"
        />
      ))}
      {canDownload && previewable && (
        <Space className="reader-actions">
          <Button
            loading={loading}
            onClick={() => (original ? setOriginal(undefined) : void preview())}
          >
            {original ? "查看提取文字" : "查看原件"}
          </Button>
          <span className="muted">原件预览使用本库下载授权</span>
        </Space>
      )}
      {error && <Alert type="error" message={error} />}
      {!original && hasOcr && (
        <Space wrap className="reader-actions">
          <Segmented<"plain" | "lines">
            aria-label="提取文字显示方式"
            options={[{ label: "纯文本", value: "plain" }, { label: "逐行核对", value: "lines" }]}
            value={view}
            onChange={setTextMode}
          />
          <Button onClick={() => void copyText()}>复制文字</Button>
        </Space>
      )}
      {original ? (
        document.mediaType === "application/pdf" ? (
          <iframe
            title="PDF原件预览"
            src={target?.page ? `${original}#page=${target.page}` : original}
            style={{ width: "100%", height: "65vh", border: 0 }}
          />
        ) : (
          <img
            alt={document.filename}
            src={original}
            style={{ maxWidth: "100%" }}
          />
        )
      ) : hasOcr && view === "plain" ? (
        <ExtractedText segments={segments} body={document.content ?? ""} renderText={textWithCitation} className="document-content" />
      ) : segments.some(Boolean) ? (
        <div className="parsed-segments">
          {segments.map((segment, index) => segment && (
            <section key={index} className="parsed-segment">
              <Space wrap>
                {segment.label && <Tag>{segment.label}</Tag>}
                {segment.confidence != null && (
                  <span className="muted">
                    识别置信度 {(segment.confidence * 100).toFixed(0)}%
                  </span>
                )}
              </Space>
              <article className="document-content">
                {textWithCitation(segment.text, index)}
              </article>
            </section>
          ))}
        </div>
      ) : document.content ? (
        <article className="document-content">
          {textWithCitation(document.content, null)}
        </article>
      ) : (
        <Empty description="提取内容暂不可用" />
      )}
    </>
  );
}
