import { Alert, Button, Empty, InputNumber, Segmented, Select, Spin, Tooltip } from "antd";
import { ColumnWidthOutlined, DragOutlined, InfoCircleOutlined, LeftOutlined, ReloadOutlined, RightOutlined, RotateRightOutlined, ZoomInOutlined, ZoomOutOutlined } from "@ant-design/icons";
import { lazy, Suspense, useEffect, useRef, useState } from "react";
import type { PointerEvent, ReactNode } from "react";
import { documentFormat, OfficePreview, officeFormats, PreviewImage, previewHasImage, previewPath, rasterFormats, slideAspectRatio } from "../reading/OriginalPreview";
import type { Preview } from "../reading/OriginalPreview";
import { api, ApiError } from "../api";
import type { CitationLocation } from "../api";
import type { Document } from "../api";
import { parseStates } from "../labels";
import { highlightText, searchPattern } from "../searchMatch";
import ParsedContent from "./ParsedContent";
import { useSourceAnnotation } from "./SourceAnnotation";
import type { SourceSelection, SourceLocation } from "./SourceAnnotation";
import "./SourceViewer.css";

export type SearchMatch = { term: string; mode: string };
type View = "source" | "syntax" | "extracted";
type Zoom = "fit" | number;
const MarkdownPreview = lazy(() => import("./MarkdownPreview"));
function sourcePage(document: Document, match?: SearchMatch) {
  if (!match || !/\.(pdf|pptx)$/i.test(document.filename)) return 1;
  const pattern = searchPattern(match.term, match.mode);
  if (!pattern) return 1;
  try {
    const segments: { page?: number; text?: string }[] = JSON.parse(document.locationsJson ?? "[]");
    return segments.find(({ page, text }) => page && text && text.search(pattern) !== -1)?.page ?? 1;
  } catch { return 1; }
}
function Tool({ label, children }: { label: string; children: ReactNode }) { return <Tooltip title={label}>{children}</Tooltip>; }

export default function SourceViewer({ document, match, onSelection, annotation, mode = "embedded", historical = false, citation, initialPage, previewRequest, onPreviewError, onCopy }: {
  document: Document; match?: SearchMatch; onSelection?: (selection: SourceSelection) => void;
  annotation?: SourceLocation; mode?: "embedded" | "workspace"; historical?: boolean;
  citation?: CitationLocation; initialPage?: number;
  previewRequest?: (page: number, signal: AbortSignal) => Promise<Preview>;
  onPreviewError?: (error: unknown) => void;
  onCopy?: () => Promise<void>;
}) {
  const extension = documentFormat(document.filename);
  const text = extension === "txt" || extension === "md", office = officeFormats.has(extension);
  const graphicalFormat = office || rasterFormats.has(extension);
  const revision = document.contentRevision ?? 1;
  const firstPage = initialPage && Number.isSafeInteger(initialPage) && initialPage > 0 ? initialPage : sourcePage(document, match);
  const citationKey = citation ? `${citation.contentRevision}:${citation.kind}:${citation.segmentIndex}:${citation.start}:${citation.end}:${citation.page}` : "";
  const previewFailure = useRef(onPreviewError); previewFailure.current = onPreviewError;
  const [preferredView, setView] = useState<View>("source"), [page, setPage] = useState(firstPage);
  const view = document.originalRestricted ? "extracted" : preferredView;
  const [pages, setPages] = useState(0), [pageDraft, setPageDraft] = useState<number | null>(page);
  const [preview, setPreview] = useState<Preview>(), [error, setError] = useState("");
  const [retry, setRetry] = useState(0), [zoom, setZoom] = useState<Zoom>(extension === "xlsx" ? 100 : "fit");
  const [fontSize, setFontSize] = useState(17), [lineHeight, setLineHeight] = useState(1.85);
  const [rotation, setRotation] = useState(0), [hand, setHand] = useState(false);
  const [natural, setNatural] = useState({ width: 850, height: 1100 });
  const [viewport, setViewport] = useState({ width: 800, height: 600 });
  const sourceRoot = useRef<HTMLDivElement>(null), stage = useRef<HTMLDivElement>(null);
  const drag = useRef<{ x: number; y: number; left: number; top: number } | null>(null);
  const graphical = !text && view === "source", raster = graphical && !office;
  const readerLabel = extension === "pdf" ? "PDF阅读器" : extension === "md" ? "Markdown查看器" : extension === "txt" ? "文本查看器" : extension === "docx" ? "Word查看器" : extension === "xlsx" ? "Excel查看器" : extension === "pptx" ? "PPT查看器" : ["png", "jpg", "jpeg"].includes(extension) ? "图片查看器" : "文件查看器";
  const pageLabel = extension === "xlsx" ? "工作表" : extension === "pptx" ? "幻灯片" : "页";
  const previousLabel = extension === "xlsx" ? "上一个工作表" : extension === "pptx" ? "上一张幻灯片" : "上一页";
  const nextLabel = extension === "xlsx" ? "下一个工作表" : extension === "pptx" ? "下一张幻灯片" : "下一页";
  const options: { label: string; value: View }[] = [{ label: "源文件", value: "source" }];
  if (extension === "md") options.push({ label: "Markdown 源码", value: "syntax" });
  if (!text) options.push({ label: "提取文字", value: "extracted" });
  useEffect(() => {
    setView("source"); setPage(firstPage); setPageDraft(firstPage); setPages(0);
    setPreview(undefined); setError(""); setRotation(0); setHand(false);
    setZoom(extension === "xlsx" ? 100 : "fit");
    setNatural({ width: 850, height: 1100 });
    setFontSize(17); setLineHeight(1.85);
    // New documents, revisions and search targets reset the canvas, polling does not.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [document.id, revision, match?.term, match?.mode, citationKey]);
  useEffect(() => {
    const element = stage.current;
    if (!element) return;
    const update = () => setViewport({ width: element.clientWidth, height: element.clientHeight });
    const observer = new ResizeObserver(update); observer.observe(element); update();
    return () => observer.disconnect();
  }, []);
  useEffect(() => { setPageDraft(page); stage.current?.scrollTo({ top: 0, left: 0 }); }, [page, view]);
  useEffect(() => {
    if (!graphical || !graphicalFormat) return;
    const request = new AbortController(); setPreview(undefined); setError("");
    let timer: ReturnType<typeof setTimeout>;
    async function load(attempt = 0) {
      try {
        const endpoint = previewPath(document.id, revision, page, historical);
        const result = previewRequest ? await previewRequest(page, request.signal) : await api<Preview>(endpoint, { method: "POST", signal: request.signal });
        if (!request.signal.aborted) { setPreview(result); setPages(result.pages); }
      } catch (failure) {
        if (request.signal.aborted) return;
        if (failure instanceof ApiError && failure.status === 429 && attempt < 4) { timer = setTimeout(() => void load(attempt + 1), 2000); return; }
        setError(failure instanceof Error ? failure.message : "原件预览暂不可用");
        previewFailure.current?.(failure);
      }
    }
    timer = setTimeout(() => void load(), 100);
    return () => { clearTimeout(timer); request.abort(); };
  }, [document.id, graphicalFormat, graphical, page, retry, revision, historical, match?.term, match?.mode, previewRequest]);
  const annotationStatus = useSourceAnnotation(sourceRoot, graphical && pages === 0 ? undefined : annotation, revision, graphical, view, page, pages, setPage);
  function captureSelection() {
    if (!onSelection || graphical) return;
    const selected = window.getSelection();
    if (!selected || selected.isCollapsed || selected.rangeCount !== 1) return;
    const range = selected.getRangeAt(0), root = sourceRoot.current;
    if (!root?.contains(range.startContainer) || !root.contains(range.endContainer)) return;
    const parent = (node: Node) => node instanceof Element ? node : node.parentElement;
    const selector = ".source-text, .note-markdown-preview, .document-content";
    if (!parent(range.startContainer)?.closest(selector) || !parent(range.endContainer)?.closest(selector)) return;
    const quote = selected.toString().trim();
    if (quote && quote.length <= 1200) onSelection({ quote, positionLabel: view === "extracted" ? "提取文字摘录" : "原文摘录" });
  }
  const rotated = rotation % 180 !== 0;
  const baseWidth = office ? (extension === "xlsx" ? 1200 : extension === "pptx" ? 960 : 840) : rotated ? natural.height : natural.width;
  const availableWidth = Math.max(120, viewport.width - (viewport.width < 600 ? 24 : 64));
  const scale = zoom === "fit" ? graphical ? Math.min(2, availableWidth / baseWidth) : 1 : zoom / 100;
  const rotationWidth = (rotated ? natural.height : natural.width) * scale, rotationHeight = (rotated ? natural.width : natural.height) * scale;
  const slideHeight = 960 / slideAspectRatio(preview?.html);
  const frameHeight = extension === "pptx" ? Math.max(100, Math.min(10000, slideHeight)) * scale : Math.max(400, viewport.height - 110);
  const readingWidth = Math.min(860, availableWidth), canPage = graphical && pages > 1;
  const loading = graphical && !preview && !error;
  function commitPage() {
    if (!pageDraft || !Number.isInteger(pageDraft) || pageDraft < 1 || pageDraft > pages) { setPageDraft(page); return; }
    setPage(pageDraft);
  }
  function stepZoom(delta: number) { setZoom(Math.max(50, Math.min(200, Math.round(scale * 100 / 25) * 25 + delta))); }
  function panStart(event: PointerEvent<HTMLDivElement>) {
    if (!hand || !raster || event.button !== 0 || !stage.current) return;
    event.preventDefault(); drag.current = { x: event.clientX, y: event.clientY, left: stage.current.scrollLeft, top: stage.current.scrollTop };
    stage.current.setPointerCapture(event.pointerId);
  }
  function panMove(event: PointerEvent<HTMLDivElement>) {
    if (!drag.current || !stage.current) return;
    stage.current.scrollLeft = drag.current.left - (event.clientX - drag.current.x); stage.current.scrollTop = drag.current.top - (event.clientY - drag.current.y);
  }
  function panEnd(event: PointerEvent<HTMLDivElement>) { drag.current = null; if (stage.current?.hasPointerCapture(event.pointerId)) stage.current.releasePointerCapture(event.pointerId); }
  const previewHint = office ? "Office基础预览保留可识别内容与基础版式，复杂排版可能与原件有差异。" + (extension === "xlsx" ? "工作表仅展示前200行、前40列。" : extension === "docx" ? "Word按连续文档阅读，不生成虚构页码。" : "逐张展示可识别的幻灯片内容。") : "缩放基于当前生成的预览分辨率；图像文字批注可切换提取文字定位。";
  return <section className={`source-viewer source-viewer-${mode}`} aria-label={readerLabel} data-reader-type={extension}>
    <div className="source-viewer-topbar">
      <div className="source-viewer-identity"><span className="source-reader-name">{readerLabel}</span>
        {document.originalRestricted ? <span className="source-viewer-format">脱敏模式 · 仅显示提取文字</span>
          : options.length > 1 ? <Segmented<View> aria-label="资料查看方式" options={options} value={view} onChange={value => { setView(value); setHand(false); }} /> : <span className="source-viewer-format">{extension.toUpperCase() || "文件"}</span>}
      </div>
      <div className="source-viewer-tools">
        {extension === "txt" && <><Tool label="文本字号"><Select<number> aria-label="文本字号" className="source-text-size" value={fontSize} onChange={setFontSize} options={[14, 16, 17, 18, 20, 24].map(value => ({ value, label: `${value}号` }))} /></Tool>
          <Tool label="文本行距"><Select<number> aria-label="文本行距" className="source-text-leading" value={lineHeight} onChange={setLineHeight} options={[{ value: 1.5, label: "紧凑" }, { value: 1.85, label: "标准" }, { value: 2.2, label: "宽松" }]} /></Tool></>}
        {office && <span className="source-preview-kind">{extension === "docx" ? "连续文档 · 基础预览" : "基础预览"}</span>}
        {graphical && <Tool label={previewHint}><Button type="text" icon={<InfoCircleOutlined aria-hidden />} aria-label="查看原件预览说明" /></Tool>}
        {document.parseState && document.parseState !== "READY" && <Tool label={`文字处理状态：${parseStates[document.parseState] ?? "处理中"}`}><span className="source-processing-state">{parseStates[document.parseState] ?? "处理中"}</span></Tool>}
        {raster && <><Tool label="顺时针旋转90度"><Button type="text" icon={<RotateRightOutlined aria-hidden />} aria-label="旋转原件" disabled={!preview?.image} onClick={() => setRotation(value => (value + 90) % 360)} /></Tool>
          <Tool label={hand ? "关闭拖动画布" : "拖动画布"}><Button type={hand ? "primary" : "text"} icon={<DragOutlined aria-hidden />} aria-label="拖动画布" aria-pressed={hand} disabled={!preview?.image} onClick={() => setHand(value => !value)} /></Tool></>}
      </div>
    </div>
    {annotationStatus && <p className="source-annotation-status" role="status">{annotationStatus}</p>}
    <div ref={stage} className={`source-stage${hand && raster ? " source-stage-hand" : ""}`} tabIndex={0} aria-label="原件阅读画布" onPointerDown={panStart} onPointerMove={panMove} onPointerUp={panEnd} onPointerCancel={panEnd}>
      <div className="source-stage-inner">
        <div className={`source-content${graphical ? " source-graphical-content" : " source-reading-sheet"}`} ref={sourceRoot} style={graphical ? undefined : { width: readingWidth, fontSize: `${fontSize * scale}px`, lineHeight }} onPointerUp={captureSelection} onKeyUp={captureSelection}>
          {view === "extracted" ? <ParsedContent document={document} canDownload={false} citation={citation} onCopy={onCopy} /> : text ? (
            extension === "md" && view === "source" ? <Suspense fallback={<div className="source-loading" role="status"><Spin size="small" />正在排版 Markdown</div>}><MarkdownPreview content={document.content ?? ""} label="Markdown 原文" /></Suspense>
              : <pre className={`source-text${view === "syntax" ? " source-syntax" : ""}`}>{match ? highlightText(document.content ?? "", match.term, match.mode) : document.content ?? ""}</pre>
          ) : !graphicalFormat ? <Empty description="此格式暂不支持在线预览"><p>可通过阅读工具栏下载原文件，使用对应软件打开。</p></Empty>
            : error ? <Alert type="warning" showIcon message={error} action={<div className="source-preview-error-actions"><Button icon={<ReloadOutlined aria-hidden />} onClick={() => setRetry(value => value + 1)}>重试预览</Button>{page !== 1 && <Button onClick={() => { setPage(1); setRetry(value => value + 1); }}>返回首页</Button>}</div>} />
              : loading ? <div className="source-loading" role="status"><Spin />正在打开源文件</div>
                : previewHasImage(preview?.image) ? <div className="source-image-paper" style={{ width: rotationWidth, height: rotationHeight }}><PreviewImage className="source-image" draggable={false}
                  style={{ width: natural.width * scale, height: natural.height * scale, transform: `translate(-50%, -50%) rotate(${rotation}deg)` }}
                  image={preview.image} alt={extension === "pdf" ? `${document.filename} 第${page}页` : document.filename}
                  onLoad={event => setNatural({ width: event.currentTarget.naturalWidth, height: event.currentTarget.naturalHeight })} onError={() => setError("原件图像未能显示，请重试预览")} /></div>
                  : preview?.html !== undefined && preview.html !== null ? <div className="source-office-paper" style={{ width: baseWidth * scale, height: frameHeight }}>
                    <OfficePreview className={`source-office source-office-${extension}`} style={{ width: baseWidth, height: frameHeight / scale, zoom: scale }} html={preview.html} format={extension} width={baseWidth} title={`${document.filename} 预览`} />
                  </div>
                    : <Empty description="在线预览暂不可用" />}
        </div>
      </div>
    </div>
    <div className="source-viewer-bottom" aria-label="阅读控制栏">
      {graphical && pages > 0 && ["pdf", "xlsx", "pptx"].includes(extension) && <div className="source-page-tools" aria-label={`${pageLabel}导航`}>
        <Tool label={previousLabel}><Button type="text" icon={<LeftOutlined aria-hidden />} aria-label={previousLabel} disabled={!canPage || page <= 1 || loading} onClick={() => setPage(page - 1)} /></Tool>
        <InputNumber aria-label={`跳转${pageLabel}`} className="source-page-number" controls={false} min={1} max={pages} precision={0} value={pageDraft} disabled={loading} onChange={setPageDraft} onPressEnter={commitPage} onBlur={commitPage} />
        <span className="source-page-total" aria-live="polite">/ {pages}</span>
        <Tool label={nextLabel}><Button type="text" icon={<RightOutlined aria-hidden />} aria-label={nextLabel} disabled={!canPage || page >= pages || loading} onClick={() => setPage(page + 1)} /></Tool>
      </div>}
      <div className="source-zoom-tools">
        <Tool label="缩小"><Button type="text" icon={<ZoomOutOutlined aria-hidden />} aria-label="缩小原件" disabled={scale <= 0.5} onClick={() => stepZoom(-25)} /></Tool>
        <Select<Zoom> aria-label="原件缩放比例" className="source-zoom-select" value={zoom} onChange={setZoom} popupMatchSelectWidth={false} options={[{ value: "fit", label: "适宽" }, ...[50, 75, 100, 125, 150, 175, 200].map(value => ({ value, label: `${value}%` }))]} />
        <Tool label="放大"><Button type="text" icon={<ZoomInOutlined aria-hidden />} aria-label="放大原件" disabled={scale >= 2} onClick={() => stepZoom(25)} /></Tool>
        <Tool label="适合宽度"><Button type="text" icon={<ColumnWidthOutlined aria-hidden />} aria-label="原件适宽" onClick={() => setZoom("fit")} /></Tool>
        <Tool label="预览100%显示"><Button type="text" aria-label="预览100%显示" className="source-original-size" onClick={() => setZoom(100)}>100%</Button></Tool>
      </div>
      {graphical && preview?.title && <span className="source-sheet-title" title={preview.title}>{preview.title}</span>}
    </div>
  </section>;
}
