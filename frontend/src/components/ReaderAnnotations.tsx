import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Empty, Form, Input, InputNumber, Popconfirm, Select, Space, Spin, Tag } from "antd";
import { HighlightOutlined } from "@ant-design/icons";
import { api, ApiError, json } from "../api";
import type { Document, Library } from "../api";
import ReaderFloatingPanel, { useReaderFloatingPanel } from "./ReaderFloatingPanel";
import "./ReaderAnnotations.css";

export interface SelectedQuote { quote: string; positionLabel?: string; page?: number }
export interface AnnotationAnchor extends SelectedQuote { contentRevision: number; color?: string }
interface Annotation extends AnnotationAnchor {
  id: number; documentId: number; body: string; color: string; version: number;
  createdAt: string; updatedAt: string; historical: boolean;
}
interface Page { items: Annotation[]; nextBefore: number | null }
interface Draft extends AnnotationAnchor { body: string; color: string }
const colors = [{ value: "YELLOW", label: "黄色" }, { value: "GREEN", label: "绿色" }, { value: "BLUE", label: "蓝色" }, { value: "PINK", label: "粉色" }];

export default function ReaderAnnotations({ document, library, selection, onLocate, onSelectionConsumed }: {
  document: Document; library?: Library; selection?: SelectedQuote;
  onLocate?: (anchor: AnnotationAnchor) => void;
  onSelectionConsumed?: () => void;
}) {
  const { message, modal } = App.useApp();
  const revision = document.contentRevision ?? 1;
  const fresh = (): Draft => ({ quote: "", positionLabel: "", body: "", color: "YELLOW", contentRevision: revision });
  const [before, setBefore] = useState<number>();
  const [composing, setComposing] = useState(false);
  const [draft, setDraft] = useState<Draft>(fresh), [editing, setEditing] = useState<Annotation>();
  const [dirty, setDirty] = useState(false), [busy, setBusy] = useState(false), [error, setError] = useState("");
  const epoch = useRef(0), write = useRef<AbortController | undefined>(undefined);
  const confirmation = useRef<{ destroy: () => void } | undefined>(undefined);
  function discard(): Promise<boolean> {
    if (busy) { message.info("正在保存批注，请稍后切换工具。"); return Promise.resolve(false); }
    if (!dirty) return Promise.resolve(true);
    return new Promise(resolve => { confirmation.current = modal.confirm({ title: "放弃未保存的个人批注？", okText: "放弃修改", cancelText: "继续编辑", onOk: () => resolve(true), onCancel: () => resolve(false) }); });
  }
  const { open, requestOpen, requestClose, forceClose } = useReaderFloatingPanel(`${document.id}:annotations`, {
    beforeClose: discard,
    onClosed: () => { epoch.current++; confirmation.current?.destroy(); confirmation.current = undefined; write.current?.abort(); reset(); setBusy(false); setBefore(undefined); },
  });
  const route = `/documents/${document.id}/annotations`;
  const notes = useQuery({ queryKey: ["reader-annotations", document.id, revision, before],
    queryFn: ({ signal }) => api<Page>(route + (before ? `?before=${before}` : ""), { signal }),
    enabled: open, retry: false, gcTime: 0, refetchInterval: open ? 5000 : false,
    refetchOnWindowFocus: "always" });
  useEffect(() => {
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "annotations", dirty } }));
    const unload = (event: BeforeUnloadEvent) => { if (dirty) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", unload);
    return () => {
      window.removeEventListener("beforeunload", unload);
      window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "annotations", dirty: false } }));
    };
  }, [dirty, document.id]);
  useEffect(() => () => { epoch.current++; confirmation.current?.destroy(); confirmation.current = undefined; write.current?.abort(); }, [document.id]);
  useEffect(() => { reset(); setBusy(false); setBefore(undefined); }, [document.id]);
  useEffect(() => {
    if (notes.error instanceof ApiError && [401, 403, 404].includes(notes.error.status)) {
      forceClose();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [notes.error]);
  function guard(action: () => void) {
    const expected = epoch.current;
    void discard().then(allowed => { if (allowed && epoch.current === expected) action(); });
  }
  function reset() { setEditing(undefined); setComposing(false); setDraft(fresh()); setDirty(false); setError(""); }
  function patch(value: Partial<Draft>) { setDraft(current => ({ ...current, ...value })); setDirty(true); setError(""); }
  const writable = library?.state === "ACTIVE";
  const unavailable = notes.isError || !notes.data;
  async function save() {
    if (busy || !writable || unavailable) return;
    const expected = epoch.current, controller = new AbortController(); write.current = controller;
    setBusy(true); setError("");
    try {
      await api(editing ? `${route}/${editing.id}` : route, { ...json(editing ? "PUT" : "POST", editing
        ? { version: editing.version, body: draft.body, color: draft.color }
        : { ...draft, positionLabel: draft.positionLabel ?? "", page: draft.page ?? null }), signal: controller.signal });
      if (controller.signal.aborted || epoch.current !== expected) return;
      reset(); setBefore(undefined); await notes.refetch();
      if (epoch.current === expected && !controller.signal.aborted) message.success("个人批注已保存");
    } catch (failure) {
      if (controller.signal.aborted || epoch.current !== expected) return;
      setError((failure as Error).message);
      if (failure instanceof ApiError && [401, 403, 404].includes(failure.status)) await notes.refetch();
    } finally { if (epoch.current === expected) setBusy(false); }
  }
  return <>
    <Button icon={<HighlightOutlined aria-hidden />} aria-expanded={open} title={selection?.quote ? "已选取原文，点击创建个人批注" : undefined} onClick={async () => {
      const selected = selection;
      if (!await requestOpen()) return;
      if (!selected?.quote || !writable) return;
      if (dirty) { message.info("已有未保存批注，请先保存或放弃草稿"); return; }
      setEditing(undefined); setComposing(true); setDraft({ ...fresh(), ...selected }); setDirty(true); setError("");
      onSelectionConsumed?.();
    }}>个人批注</Button>
    <ReaderFloatingPanel title="个人批注" open={open} width={480} onClose={() => void requestClose()}>
      <p className="muted reader-annotation-intro">仅本人可见 · 随原内容版本保存</p>
      {!writable && <Alert type="info" showIcon message="知识库当前只读，可查看已有批注" />}
      {notes.isError ? <Alert type="error" message="批注当前不可用，旧列表已隐藏" action={<Button onClick={() => void notes.refetch()}>重试批注</Button>} /> : <>
        {composing ? <section className="reader-annotation-editor" aria-label="批注编辑区">
          <div className="reader-annotation-heading"><h3>{editing ? "编辑个人批注" : "新建个人批注"}</h3><Button disabled={busy} onClick={() => guard(reset)}>返回批注列表</Button></div>
          <p className="muted">内容版本 V{draft.contentRevision}</p>
          {draft.contentRevision !== revision && <Alert type="warning" message="原内容版本已变化，摘录不会自动迁移。可保留历史批注，或放弃草稿后重新选取当前原文。" />}
          <Form layout="vertical" disabled={busy || !writable || unavailable} onFinish={() => void save()}>
            <Form.Item label="原文摘录" required extra={editing ? "原文位置固定；新位置请另建批注。" : "可在可选文字视图中选取，或手工填写，最多1200字。"}>
              <Input.TextArea aria-label="批注原文摘录" value={draft.quote} disabled={!!editing || busy || !writable || unavailable} maxLength={1200} rows={3} onChange={event => patch({ quote: event.target.value })} />
            </Form.Item>
            <div className="reader-annotation-fields">
              <Form.Item label="页码（选填）"><InputNumber aria-label="批注页码" min={1} max={100000} precision={0} value={draft.page} disabled={!!editing || busy || !writable || unavailable} onChange={value => patch({ page: value ?? undefined })} /></Form.Item>
              <Form.Item label="位置说明（选填）"><Input aria-label="批注位置说明" value={draft.positionLabel} disabled={!!editing || busy || !writable || unavailable} maxLength={160} placeholder="例如：第2页 / 费用标准段" onChange={event => patch({ positionLabel: event.target.value })} /></Form.Item>
              <Form.Item label="高亮颜色"><Select aria-label="批注高亮颜色" value={draft.color} options={colors} onChange={color => patch({ color })} /></Form.Item>
            </div>
            <Form.Item label="个人批注（选填）"><Input.TextArea aria-label="个人批注内容" value={draft.body} maxLength={2000} rows={3} onChange={event => patch({ body: event.target.value })} /></Form.Item>
            <Space wrap><Button type="primary" htmlType="submit" loading={busy} disabled={busy || !writable || unavailable || !draft.quote.trim() || (!editing && draft.contentRevision !== revision)}>保存批注</Button>
              <Button disabled={busy} onClick={() => guard(reset)}>放弃草稿</Button></Space>
          </Form>
          {error && <Alert type="error" className="content-alert" message={error} description="如内容或批注已由其他窗口修改，请保留当前草稿核对，或放弃草稿后重新读取。" />}
        </section> : <section className="reader-annotation-list" aria-label="我的批注列表">
          <div className="reader-annotation-heading"><h3>已保存批注</h3><Space><Button loading={notes.isFetching} onClick={() => void notes.refetch()}>刷新</Button><Button type="primary" disabled={busy || !writable || unavailable} onClick={() => { reset(); setComposing(true); }}>新建批注</Button></Space></div>
          {notes.isFetching ? <Spin aria-label="正在读取个人批注" /> : !notes.data?.items.length ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="还没有个人批注" /> : notes.data.items.map(item => <article key={item.id}>
            <Space wrap><Tag>V{item.contentRevision}</Tag>{item.historical && <Tag color="orange">历史版本，未迁移</Tag>}<span className="muted">{item.page ? `第${item.page}页` : "原文摘录"}{item.positionLabel ? ` · ${item.positionLabel}` : ""}</span></Space>
            <blockquote><mark className={`reader-annotation-${item.color.toLowerCase()}`}>{item.quote}</mark></blockquote>
            {item.body && <p className="reader-annotation-body">{item.body}</p>}
            <p className="muted reader-annotation-time">更新于 {new Date(item.updatedAt).toLocaleString()}</p>
            <Space wrap><Button disabled={item.historical || item.contentRevision !== revision || !onLocate} onClick={() => guard(() => { onLocate?.({ quote: item.quote, page: item.page, positionLabel: item.positionLabel, contentRevision: item.contentRevision, color: item.color }); void requestClose(); })}>定位原文</Button>
              {writable && <><Button disabled={busy} onClick={() => guard(() => { setEditing(item); setComposing(true); setDraft(item); setDirty(false); setError(""); })}>编辑批注</Button>
                <Popconfirm title="删除这条个人批注？" onConfirm={async () => {
                  if (dirty) { message.warning("请先保存或放弃当前草稿"); return; }
                  const expected = epoch.current, controller = new AbortController(); write.current = controller;
                  setBusy(true); try {
                    await api(`${route}/${item.id}?version=${item.version}`, { method: "DELETE", signal: controller.signal });
                    if (epoch.current !== expected || controller.signal.aborted) return;
                    reset(); await notes.refetch();
                    if (epoch.current === expected) message.success("个人批注已删除");
                  }
                  catch (failure) { if (epoch.current === expected && !controller.signal.aborted) { message.error((failure as Error).message); await notes.refetch(); } }
                  finally { if (epoch.current === expected) setBusy(false); }
                }}><Button danger disabled={busy}>删除批注</Button></Popconfirm></>}
            </Space>
          </article>)}
          <Space wrap>{before !== undefined && <Button onClick={() => setBefore(undefined)}>返回最新批注</Button>}{notes.data?.nextBefore != null && <Button onClick={() => setBefore(notes.data!.nextBefore!)}>更早批注</Button>}</Space>
        </section>}
      </>}
    </ReaderFloatingPanel>
  </>;
}
