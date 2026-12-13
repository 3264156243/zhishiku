import { useCallback, useEffect, useRef, useState } from "react";
import type { ReactNode } from "react";
import { App, Button, Empty, Space, Tag, Tooltip } from "antd";
import { ArrowLeftOutlined, DownloadOutlined, FileTextOutlined, InfoCircleOutlined, UnorderedListOutlined, MoreOutlined } from "@ant-design/icons";
import { downloadDocument } from "../api";
import type { Document, Library } from "../api";
import { statuses } from "../labels";
import { hasPermission } from "../permissions";
import DocumentActions from "./DocumentActions";
import ParseTaskReport from "./ParseTaskReport";
import ReviewReminder from "./ReviewReminder";
import DocumentComments from "./DocumentComments";
import DocumentMetadata from "./DocumentMetadata";
import DocumentSharing from "./DocumentSharing";
import { DocumentNoteOrigin } from "./NoteSubmission";
import SourceViewer from "./SourceViewer";
import type { SearchMatch } from "./SourceViewer";
import ReaderAnnotations from "./ReaderAnnotations";
import ReaderFloatingPanel, { useReaderFloatingPanel } from "./ReaderFloatingPanel";
import type { SourceSelection, SourceLocation } from "./SourceAnnotation";
import "./DocumentReader.css";

export interface DocumentReaderProps {
  document: Document;
  library?: Library;
  userId: number;
  commentTarget?: number;
  reviewRevision?: number;
  searchMatch?: SearchMatch;
  primaryActions?: ReactNode;
  reviewStatus?: ReactNode;
  reviewTools?: ReactNode;
  headerActions?: ReactNode;
  returnToNoteSubmission?: boolean;
  onClose: () => void;
  onOpenOrigin: (id: number) => void;
  onCloseComment: () => void;
  onChanged: () => Promise<void>;
  onDeleted: () => void;
}

export default function DocumentReader({
  document, library, userId, commentTarget, reviewRevision, searchMatch,
  primaryActions, reviewStatus, reviewTools, headerActions, returnToNoteSubmission, onClose, onOpenOrigin, onCloseComment, onChanged, onDeleted,
}: DocumentReaderProps) {
  const { message, modal } = App.useApp();
  const root = useRef<HTMLElement>(null);
  const metadataDraft = useRef({ dirty: false, busy: false });
  const onMetadataDraft = useCallback((dirty: boolean, busy: boolean) => { metadataDraft.current = { dirty, busy }; }, []);
  const info = useReaderFloatingPanel(`${document.id}:info`, { beforeClose: () => {
    if (metadataDraft.current.busy) return false;
    if (!metadataDraft.current.dirty) return true;
    return new Promise<boolean>(resolve => modal.confirm({ title: "资料修改尚未保存，确定关闭？", zIndex: 1800,
      okText: "放弃修改并关闭", cancelText: "继续编辑", onOk: () => resolve(true), onCancel: () => resolve(false) }));
  } });
  const manage = useReaderFloatingPanel(`${document.id}:manage`);
  const review = useReaderFloatingPanel(`${document.id}:review`);
  const noteOrigin = useReaderFloatingPanel(`${document.id}:note-origin`);
  const outline = useReaderFloatingPanel(`${document.id}:outline`);
  const [headings, setHeadings] = useState<{ label: string; level: number; target: HTMLElement }[]>([]);
  const [selection, setSelection] = useState<SourceSelection>();
  const [annotation, setAnnotation] = useState<SourceLocation>();
  const [downloading, setDownloading] = useState(false);
  useEffect(() => { setSelection(undefined); setAnnotation(undefined); }, [document.id, document.contentRevision]);
  useEffect(() => {
    const previous = window.document.title;
    window.document.title = `${document.title} · 知序阅读器`;
    root.current?.focus({ preventScroll: true });
    return () => { window.document.title = previous; };
  }, [document.id, document.title]);
  useEffect(() => {
    const back = (event: KeyboardEvent) => {
      if (event.altKey && event.key === "ArrowLeft") {
        event.preventDefault();
        const hasModal = [...window.document.querySelectorAll<HTMLElement>(".ant-modal-wrap")].some(element => element.getClientRects().length > 0 && getComputedStyle(element).display !== "none");
        if (!hasModal) onClose();
      }
    };
    window.addEventListener("keydown", back);
    return () => window.removeEventListener("keydown", back);
  }, [onClose]);
  const published = document.status === "PUBLISHED";
  const canManage = hasPermission(library, "MANAGE");
  const canDownload = !document.originalRestricted && hasPermission(library, "DOWNLOAD");
  const extension = document.filename.split(".").pop()?.toUpperCase() ?? "FILE";
  async function openOutline() {
    const targets = [...(root.current?.querySelectorAll<HTMLElement>(".source-content .note-markdown-preview h1, .source-content .note-markdown-preview h2, .source-content .note-markdown-preview h3, .source-content .note-markdown-preview h4") ?? [])];
    setHeadings(targets.map(target => ({ label: target.textContent ?? "", level: Number(target.tagName.slice(1)), target })));
    await outline.requestOpen();
  }
  return <main className="document-reader reader-workspace" aria-label="资料阅读器" tabIndex={-1} ref={root}>
    <header className="reader-workspace-header">
      <Tooltip title={returnToNoteSubmission ? "返回入库资料（Alt + ←）" : "返回列表（Alt + ←）"}>
        <Button type="text" icon={<ArrowLeftOutlined aria-hidden />} aria-label={returnToNoteSubmission ? "返回入库资料" : "返回资料列表"} onClick={onClose}>
          <span className="reader-back-label">返回</span>
        </Button>
      </Tooltip>
      <div className="reader-file-identity"><FileTextOutlined aria-hidden /><div><h1 title={document.title}>{document.title}</h1><span>{extension} <span aria-hidden>·</span> V{document.contentRevision ?? 1}</span></div>
        {document.status !== "PUBLISHED" && <Tag>{statuses[document.status] ?? document.status}</Tag>}
        {document.restricted && <Tag>受限资料</Tag>}
      </div>
      <div className="reader-primary-actions"><Space size={6}>{primaryActions}
        <Tooltip title={canDownload ? "下载原文件" : "需要下载权限"}><Button type="text" icon={<DownloadOutlined aria-hidden />} aria-label="下载原文件" loading={downloading} disabled={!canDownload} onClick={async () => {
          setDownloading(true);
          try { await downloadDocument(document.id, document.filename); message.success("已开始下载"); }
          catch (error) { message.error((error as Error).message); }
          finally { setDownloading(false); }
        }} /></Tooltip>
        {headerActions}
      </Space></div>
    </header>
    <div className="reader-workspace-body">
      <div className="reader-stage"><SourceViewer key={`source:${document.id}:${document.contentRevision ?? 1}`} mode="workspace" document={document} match={searchMatch} onSelection={setSelection}
        annotation={annotation} /></div>
      <aside className="reader-tool-rail" aria-label="阅读工具">
        {extension === "PDF" && document.status !== "PUBLISHED" && <ParseTaskReport documentId={document.id} />}
        {extension === "MD" && <Button type="text" icon={<UnorderedListOutlined aria-hidden />} aria-expanded={outline.open} onClick={() => void openOutline()}>文档目录</Button>}
        {published && document.parseState === "READY" && <ReaderAnnotations document={document} library={library} selection={selection} onSelectionConsumed={() => setSelection(undefined)}
          onLocate={anchor => { setSelection(undefined); setAnnotation({ ...anchor, requestId: Date.now() }); }} />}
        {published && document.parseState === "READY" && <DocumentComments key={`comments:${document.id}:${commentTarget ?? ""}`}
          documentId={document.id} target={commentTarget} canWrite={library?.state === "ACTIVE"} onClose={onCloseComment} />}
        <Button type="text" icon={<InfoCircleOutlined aria-hidden />} aria-expanded={info.open} onClick={() => void (info.open ? info.requestClose() : info.requestOpen())}>资料信息</Button>
        {document.noteSubmission && <Button type="text" aria-expanded={noteOrigin.open} onClick={() => void (noteOrigin.open ? noteOrigin.requestClose() : noteOrigin.requestOpen())}>核对入库来源</Button>}
        {reviewStatus && <Button type="text" aria-expanded={review.open} onClick={() => void (review.open ? review.requestClose() : review.requestOpen())}>审核进度</Button>}
        {reviewTools}
        <Button type="text" icon={<MoreOutlined aria-hidden />} aria-expanded={manage.open} onClick={() => void (manage.open ? manage.requestClose() : manage.requestOpen())}>更多操作</Button>
      </aside>
    </div>
    <ReaderFloatingPanel title="文档目录" open={outline.open} onClose={() => void outline.requestClose()}>
      {headings.length ? <nav className="reader-outline">{headings.map((heading, index) => <button key={index} style={{ paddingInlineStart: 12 + (heading.level - 1) * 12 }} onClick={() => {
        if (heading.target.isConnected) heading.target.scrollIntoView({ block: "start", behavior: "smooth" });
        else message.info("查看方式已变化，请重新打开目录。");
      }}>{heading.label}</button>)}</nav> : <Empty description="当前查看方式没有可用目录" />}
    </ReaderFloatingPanel>
    <ReaderFloatingPanel title="资料信息" open={info.open} onClose={() => void info.requestClose()}>
      <dl className="reader-file-facts"><dt>文件</dt><dd>{document.filename}</dd><dt>大小</dt><dd>{(document.byteSize / 1024).toFixed(1)} KB</dd><dt>状态</dt><dd>{statuses[document.status] ?? document.status}</dd></dl>
      <DocumentMetadata document={document} library={library} onChanged={onChanged} onDraftState={onMetadataDraft} />
      {document.noteSubmission === undefined && extension === "MD" && <DocumentNoteOrigin documentId={document.id} read={onOpenOrigin} />}
    </ReaderFloatingPanel>
    <ReaderFloatingPanel title="入库来源" open={noteOrigin.open} onClose={() => void noteOrigin.requestClose()}>
      <DocumentNoteOrigin documentId={document.id} read={onOpenOrigin} expected />
    </ReaderFloatingPanel>
    <ReaderFloatingPanel title="审核进度与联系人" open={review.open} onClose={() => void review.requestClose()}>{reviewStatus}</ReaderFloatingPanel>
    <ReaderFloatingPanel title="资料管理" open={manage.open} onClose={() => void manage.requestClose()} keepMounted>
      <p className="reader-panel-description">修订、整理与访问控制</p>
      <div className="reader-management-actions">
        {document.status === "PENDING" && canManage && document.authorId !== userId && <ReviewReminder id={document.id} />}
        {published && (canManage || document.authorId === userId) && <DocumentSharing documentId={document.id} canCreate={document.parseState === "READY"} />}
        <DocumentActions key={`actions:${document.id}:${reviewRevision ?? 0}`} document={document} reviewRevision={reviewRevision} library={library} userId={userId}
          showDownload={false} onChanged={onChanged} onDeleted={onDeleted} />
      </div>
    </ReaderFloatingPanel>
  </main>;
}
