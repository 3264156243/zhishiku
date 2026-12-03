import { Alert, App, Button, Form, Input, Space, Spin } from "antd";
import { MessageOutlined } from "@ant-design/icons";
import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError, json } from "../api";
import ReaderFloatingPanel, { useReaderFloatingPanel } from "./ReaderFloatingPanel";
import "./DocumentComments.css";

interface Comment { id: number; author: string; displayName: string; body: string; createdAt: string }
interface CommentPage { items: Comment[]; nextBefore: number | null }
type CommentRequest = <T>(route: string, options: RequestInit) => Promise<T>;

function CommentCard({ comment, highlighted = false }: { comment: Comment; highlighted?: boolean }) {
  const card = useRef<HTMLElement>(null);
  useEffect(() => { if (highlighted) card.current?.focus(); }, [highlighted]);
  return <article ref={card} tabIndex={highlighted ? -1 : undefined} className={highlighted ? "comment-card comment-card-highlight" : "comment-card"}>
    {highlighted && <strong className="comment-context">通知关联的评论</strong>}
    <header><strong>{comment.displayName}</strong><span className="muted">@{comment.author}</span>
      <time className="muted" dateTime={comment.createdAt}>{new Date(comment.createdAt).toLocaleString()}</time></header>
    <p>{comment.body}</p>
  </article>;
}

function Comments({ route, target, canWrite, onDirty, onSaving, onRevoked, request }: {
  route: string; target?: number; canWrite: boolean; onDirty: (dirty: boolean) => void;
  onSaving: (saving: boolean) => void; onRevoked: () => void;
  request: CommentRequest;
}) {
  const [page, setPage] = useState<CommentPage>(), [focusComment, setFocusComment] = useState<Comment>();
  const [before, setBefore] = useState<number>(), [revision, setRevision] = useState(0);
  const [loadError, setLoadError] = useState(""), [submitError, setSubmitError] = useState("");
  const [saving, setSaving] = useState(false), [submitted, setSubmitted] = useState(false);
  const [form] = Form.useForm<{ body: string; mentions?: string }>();
  const alive = useRef(true), write = useRef<AbortController | undefined>(undefined);
  const revoked = useRef(onRevoked); revoked.current = onRevoked;
  useEffect(() => {
    alive.current = true;
    return () => { alive.current = false; write.current?.abort(); };
  }, []);
  useEffect(() => {
    let pending: AbortController | undefined;
    function load() {
      pending?.abort();
      if (document.visibilityState === "hidden") { setPage(undefined); setFocusComment(undefined); return; }
      const controller = new AbortController(); pending = controller;
      const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(4000)]);
      Promise.all([
        request<CommentPage>(before === undefined ? route : `${route}?before=${before}`, { signal }),
        target === undefined ? undefined : request<Comment>(`${route}/${target}`, { signal }),
      ]).then(([comments, pointed]) => {
        if (!controller.signal.aborted) { setPage(comments); setFocusComment(pointed); setLoadError(""); }
      }).catch((error: unknown) => {
        if (controller.signal.aborted) return;
        setPage(undefined); setFocusComment(undefined); setLoadError((error as Error).message);
        if (error instanceof ApiError && [401, 403, 404].includes(error.status)) revoked.current();
      });
    }
    setPage(undefined); setFocusComment(undefined); setLoadError(""); load();
    const timer = window.setInterval(load, 5000);
    document.addEventListener("visibilitychange", load); window.addEventListener("focus", load);
    return () => { pending?.abort(); window.clearInterval(timer); document.removeEventListener("visibilitychange", load); window.removeEventListener("focus", load); };
  }, [route, target, before, revision, request]);
  function latest() { setBefore(undefined); setRevision(value => value + 1); }
  return <div className="document-comments">
    <section className="comment-thread" aria-label="资料评论列表">
      <div className="comment-toolbar"><h3>讨论记录</h3><Button size="small" onClick={latest}>刷新评论</Button></div>
      {loadError ? <Alert showIcon type="error" message="讨论当前不可用，旧记录已隐藏" description={loadError} action={<Button size="small" onClick={latest}>重试</Button>} />
        : !page ? <Spin aria-label="正在读取评论" /> : <>
          {focusComment && <CommentCard comment={focusComment} highlighted />}
          {page.items.filter(comment => comment.id !== target).map(comment => <CommentCard key={comment.id} comment={comment} />)}
          {!focusComment && page.items.length === 0 && <p className="muted">暂无讨论。可在下方发表与这份资料有关的意见。</p>}
          <Space wrap>{before !== undefined && <Button size="small" onClick={latest}>返回最新评论</Button>}
            {page.nextBefore !== null && <Button size="small" onClick={() => setBefore(page.nextBefore!)}>查看较早评论</Button>}</Space>
        </>}
    </section>
    {canWrite ? <Form className="comment-composer" form={form} layout="vertical" disabled={saving}
      onValuesChange={(_, values) => { onDirty(Boolean(values.body || values.mentions)); setSubmitted(false); }}
      onFinish={async ({ body, mentions }) => {
        if (saving || !page || loadError) return;
        const controller = new AbortController(); write.current = controller;
        setSaving(true); onSaving(true); setSubmitted(false); setSubmitError("");
        try {
          const accounts = [...new Set((mentions ?? "").split(/[\s,，、]+/).filter(Boolean).map(name => name.replace(/^@/, "")))];
          await request(route, { ...json("POST", { body, mentions: accounts }),
            signal: AbortSignal.any([controller.signal, AbortSignal.timeout(10000)]) });
          if (!alive.current || controller.signal.aborted) return;
          form.resetFields(); onDirty(false); setSubmitted(true); latest();
        } catch (error) {
          if (!alive.current || controller.signal.aborted) return;
          setSubmitError((error as Error).message);
          if (error instanceof ApiError && [401, 403, 404].includes(error.status)) revoked.current();
        } finally { if (alive.current && !controller.signal.aborted) { setSaving(false); onSaving(false); } }
      }}>
      <Form.Item name="body" label="发表讨论" rules={[{ required: true, whitespace: true, message: "请输入评论内容" }]}>
        <Input.TextArea aria-label="评论内容" placeholder="写下与这份资料有关的意见" autoSize={{ minRows: 2, maxRows: 5 }} maxLength={2000} />
      </Form.Item>
      <details className="comment-mentions"><summary>提及企业账号（选填）</summary>
        <Form.Item name="mentions" extra="最多5个已有阅读权限的账号，用空格或逗号分隔。">
          <Input aria-label="提及企业账号" placeholder="例如：zhangsan, lisi" maxLength={384} autoComplete="off" />
        </Form.Item>
      </details>
      {submitError && <Alert showIcon type="error" message={submitError} />}
      <div className="comment-submit-row"><Button type="primary" htmlType="submit" loading={saving} disabled={saving || !page || !!loadError}>发表评论</Button>
        <span className="muted comment-feedback" role="status">{submitted ? "评论已发表" : ""}</span></div>
    </Form> : <p className="muted comment-readonly">知识库当前只读，可查看已有讨论。</p>}
  </div>;
}

export default function DocumentComments({ documentId, target, canWrite, onClose, request = api, container }: {
  documentId: number; target?: number; canWrite: boolean; onClose: () => void;
  request?: CommentRequest; container?: HTMLElement;
}) {
  const { modal, message } = App.useApp();
  const [dirty, setDirty] = useState(false), [saving, setSaving] = useState(false);
  const confirmation = useRef<{ destroy: () => void } | undefined>(undefined);
  const { open, requestOpen, requestClose, forceClose } = useReaderFloatingPanel(`${documentId}:comments`, {
    beforeClose: () => {
      if (saving) { message.info("正在发表评论，请稍后切换工具。"); return false; }
      if (!dirty) return true;
      return new Promise<boolean>(resolve => { confirmation.current = modal.confirm({ title: "放弃尚未发表的讨论？", okText: "放弃草稿", cancelText: "继续编辑", onOk: () => resolve(true), onCancel: () => resolve(false), getContainer: container }); });
    },
    onClosed: () => { confirmation.current?.destroy(); confirmation.current = undefined; setDirty(false); setSaving(false); onClose(); },
  });
  const revoked = useCallback(() => forceClose(), [forceClose]);
  useEffect(() => { setDirty(false); setSaving(false); }, [documentId]);
  useEffect(() => () => { confirmation.current?.destroy(); confirmation.current = undefined; }, [documentId]);
  useEffect(() => { if (target !== undefined) void requestOpen(); }, [target, documentId, requestOpen]);
  useEffect(() => {
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId, source: "comments", dirty } }));
    const unload = (event: BeforeUnloadEvent) => { if (dirty) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", unload);
    return () => { window.removeEventListener("beforeunload", unload); window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId, source: "comments", dirty: false } })); };
  }, [dirty, documentId]);
  return <>
    <Button icon={<MessageOutlined aria-hidden />} aria-label="资料评论" aria-expanded={open} onClick={() => void requestOpen()}>资料评论</Button>
    <ReaderFloatingPanel open={open} title="资料讨论" onClose={() => void requestClose()} width={460} container={container}>
      {open && <Comments route={`/documents/${documentId}/comments`} target={target} canWrite={canWrite} onDirty={setDirty} onSaving={setSaving} onRevoked={revoked} request={request} />}
    </ReaderFloatingPanel>
  </>;
}
