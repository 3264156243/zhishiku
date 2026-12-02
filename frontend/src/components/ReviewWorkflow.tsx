import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Empty, Form, Input, Modal, Select, Space, Spin, Tag } from "antd";
import { api, ApiError, json } from "../api";
import { ReviewReject } from "./ReviewControls";

type Person = { id: number; name: string };
type State = { sourceVersion: number; state: string; assignmentVersion: number; round: number;
  reviewerId: number | null; reviewerName: string | null; reviewerAvailable: boolean; canDecide: boolean; canTransfer: boolean };
type Event = { id: number; round: number; action: string; actorName: string; reviewerName: string | null;
  reason: string | null; sourceVersion: number; createdAt: string };
type History = { items: Event[]; nextBefore: number | null };
const route = (id: number) => `/documents/${id}/review-workflow`;
const labels: Record<string,string> = { SUBMITTED: "提交审核", TRANSFERRED: "转交审核", APPROVE: "批准发布", REJECT: "退回草稿", PUBLISH: "授权直接发布", CANCEL: "撤销修订" };

function ReviewerPicker({ id, revision, value, onChange }: { id: number; revision: number; value?: number; onChange: (value?: number) => void }) {
  const [term, setTerm] = useState(""), [query, setQuery] = useState("");
  const [selected, setSelected] = useState<Person>();
  useEffect(() => { const timer = setTimeout(() => setQuery(term), 250); return () => clearTimeout(timer); }, [term]);
  const people = useQuery({ queryKey: ["reviewer-candidates", id, revision, query],
    queryFn: ({ signal }) => api<Person[]>(`${route(id)}/reviewers?revision=${revision}&q=${encodeURIComponent(query)}`, { signal }), retry: false, gcTime: 0 });
  const options = [...(people.data ?? [])];
  if (selected && !options.some(p => p.id === selected.id)) options.push(selected);
  return <><Select aria-label="指定审核人" showSearch allowClear filterOption={false} searchValue={term} onSearch={setTerm}
    style={{ width: "100%" }} value={value} loading={people.isFetching} placeholder="留空进入公共审核队列"
    options={options.map(p => ({ value: p.id, label: p.name }))}
    onChange={value => { setSelected(options.find(p => p.id === value)); onChange(value); }}
    notFoundContent={people.isFetching ? <Spin size="small" /> : "未找到当前有权审核的成员"} />
    {people.isError && <Alert type="warning" showIcon message="审核人列表读取失败，可重新打开后重试。" />}</>;
}

export function ReviewSubmit({ id, revision = 0, label = "提交审核", busy, primary = true, submit }: {
  id: number; revision?: number; label?: string; busy: boolean; primary?: boolean; submit: (reviewerId?: number) => Promise<boolean>;
}) {
  const [open, setOpen] = useState(false), [reviewer, setReviewer] = useState<number>();
  return <><Button type={primary ? "primary" : "default"} loading={busy} onClick={() => { setReviewer(undefined); setOpen(true); }}>{label}</Button>
    <Modal title={label} open={open} zIndex={1600} destroyOnHidden onCancel={() => { if (!busy) setOpen(false); }}
      okText="确认提交" cancelText="取消" confirmLoading={busy} closable={!busy} keyboard={!busy} maskClosable={!busy}
      onOk={async () => { if (await submit(reviewer)) setOpen(false); }}>
      <Form layout="vertical"><Form.Item label="指定审核人" extra="留空由其他有审核权的成员处理；指定后仅该人可审批，知识库管理者可转交。">
        {open && <ReviewerPicker id={id} revision={revision} value={reviewer} onChange={setReviewer} />}
      </Form.Item></Form>
    </Modal></>;
}

export function ReviewDecision({ id, revision = 0, busy, decide }: {
  id: number; revision?: number; busy: boolean; decide: (action: string, reason?: string) => Promise<boolean>;
}) {
  const cache = useQueryClient();
  const state = useQuery({ queryKey: ["review-workflow", id, revision], queryFn: ({ signal }) => api<State>(`${route(id)}?revision=${revision}`, { signal }),
    refetchInterval: 5000, retry: false, gcTime: 0 });
  if (state.isError) return <Tag>审核权限暂不可用</Tag>;
  if (!state.data) return <Spin size="small" />;
  if (!state.data.canDecide) return <Tag>{state.data.reviewerId ? `指定审核人：${state.data.reviewerName ?? "暂不可用"}` : "当前无法审批"}</Tag>;
  const perform = async (action: string, reason?: string) => { const ok = await decide(action, reason); await cache.invalidateQueries({ queryKey: ["review-workflow", id, revision] }); return ok; };
  return <><Button type="primary" loading={busy} onClick={() => void perform("approve")}>{revision ? "批准修订" : "批准发布"}</Button>
    <ReviewReject label={revision ? "退回修订" : "退回草稿"} busy={busy} confirm={reason => perform("reject", reason)} /></>;
}

export function ReviewProcess({ id, revision = 0, onChanged }: { id: number; revision?: number; onChanged: () => Promise<void> }) {
  const { modal, message } = App.useApp(), cache = useQueryClient();
  const [open, setOpen] = useState(false), [transferring, setTransferring] = useState(false), [busy, setBusy] = useState(false);
  const [reviewer, setReviewer] = useState<number>(), [reason, setReason] = useState("");
  const [base, setBase] = useState<State>(), [cursors, setCursors] = useState<number[]>([]);
  const state = useQuery({ queryKey: ["review-workflow", id, revision], queryFn: ({ signal }) => api<State>(`${route(id)}?revision=${revision}`, { signal }), enabled: open,
    refetchInterval: open ? 5000 : false, retry: false, gcTime: 0 });
  const history = useQuery({ queryKey: ["review-workflow-history", id, revision, cursors.at(-1)],
    queryFn: ({ signal }) => api<History>(`${route(id)}/history?revision=${revision}${cursors.length ? `&before=${cursors.at(-1)}` : ""}`, { signal }),
    enabled: open, refetchInterval: open ? 5000 : false, retry: false, gcTime: 0 });
  const data = state.isError ? undefined : state.data;
  const stale = !!base && !!data && (base.sourceVersion !== data.sourceVersion || base.assignmentVersion !== data.assignmentVersion);
  const dirty = transferring && (!!reason || reviewer !== undefined);
  useEffect(() => {
    if (!open) return;
    const active = dirty || busy;
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: id, source: "review-workflow", dirty: active } }));
    const unload = (e: BeforeUnloadEvent) => { if (active) { e.preventDefault(); e.returnValue = ""; } };
    window.addEventListener("beforeunload", unload);
    return () => { window.removeEventListener("beforeunload", unload); window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: id, source: "review-workflow", dirty: false } })); };
  }, [open, dirty, busy, id]);
  useEffect(() => { if (state.error instanceof ApiError && [401,403,404].includes(state.error.status) || data && !data.canTransfer) { setTransferring(false); setReason(""); setReviewer(undefined); setBase(undefined); } }, [state.error, data]);
  function close() { if (busy) return; const done = () => { setOpen(false); setTransferring(false); setReason(""); setReviewer(undefined); setBase(undefined); };
    if (dirty) modal.confirm({ title: "转交信息尚未提交，确定关闭？", zIndex: 1800, okText: "放弃并关闭", cancelText: "继续填写", onOk: done }); else done(); }
  async function transfer() {
    if (!base || !data?.canTransfer || stale || busy || !reason.trim()) return;
    setBusy(true);
    try {
      await api(`${route(id)}/transfer?revision=${revision}`, json("POST", { sourceVersion: base.sourceVersion, assignmentVersion: base.assignmentVersion, reviewerId: reviewer ?? null, reason: reason.trim() }));
      setTransferring(false); setReason(""); setBase(undefined); setReviewer(undefined); setCursors([]);
      message.success("审核已转交"); await cache.invalidateQueries({ queryKey: ["review-workflow", id, revision] });
      await cache.invalidateQueries({ queryKey: ["review-workflow-history", id, revision] }); await onChanged();
    } catch (error) { message.error((error as Error).message); await state.refetch(); }
    finally { setBusy(false); }
  }
  return <><Button onClick={() => { setCursors([]); setOpen(true); }}>审核流转</Button>
    <Drawer title={revision ? `修订 V${revision} 审核流转` : "资料审核流转"} open={open} onClose={close} width="min(620px, 100vw)" zIndex={1400} destroyOnHidden>
      {state.isError ? <Alert type="warning" showIcon message="当前无法读取审核流转，旧信息已隐藏" action={<Button onClick={() => void state.refetch()}>重试</Button>} /> : !data ? <Spin /> : <>
        <p>{data.reviewerId ? `指定审核人：${data.reviewerName ?? "暂不可用"}` : "公共审核队列"}</p>
        {data.state === "PENDING" && data.reviewerId && !data.reviewerAvailable && <Alert type="warning" showIcon message="指定审核人当前无法审核，请知识库管理者转交。" />}
        {data.canTransfer && !transferring && <Button onClick={() => { setBase(data); setReason(""); setReviewer(undefined); setTransferring(true); }}>转交审核</Button>}
        {transferring && <Form layout="vertical" style={{ marginTop: 16 }}>
          {stale && <Alert className="content-alert" type="warning" message="审核状态已变化，请核对后重新填写转交信息"
            action={<Button onClick={() => { setBase(data); setReason(""); setReviewer(undefined); }}>按当前状态填写</Button>} />}
          <Form.Item label="新的审核人" extra="留空转回公共队列。"><ReviewerPicker id={id} revision={revision} value={reviewer} onChange={setReviewer} /></Form.Item>
          <Form.Item label="转交原因" required><Input.TextArea aria-label="转交原因" value={reason} maxLength={500} autoSize={{ minRows: 2, maxRows: 5 }} onChange={e => setReason(e.target.value)} /></Form.Item>
          <Button type="primary" loading={busy} disabled={stale || !reason.trim()} onClick={() => void transfer()}>确认转交</Button>
        </Form>}
        <h3 style={{ marginTop: 24 }}>流转记录</h3>
        {history.isError ? <Alert type="error" message="流转记录读取失败，旧记录已隐藏" /> : !history.data ? <Spin /> : !history.data.items.length ? <Empty description="暂无记录，更早的审批过程未补记。" />
          : history.data.items.map(e => <article key={e.id} style={{ paddingBlock: 12, borderBottom: "1px solid var(--border)", overflowWrap: "anywhere" }}>
            <strong>{labels[e.action] ?? e.action}</strong><p>{e.actorName} · {new Date(e.createdAt).toLocaleString("zh-CN")}{e.round ? ` · 第${e.round}次送审` : ""}</p>
            <p>{e.reviewerName ? `审核人：${e.reviewerName}` : "公共审核队列"}</p>{e.reason && <p style={{ whiteSpace: "pre-wrap" }}>{e.reason}</p>}
          </article>)}
        <Space style={{ marginTop: 12 }}><Button disabled={!cursors.length} onClick={() => setCursors(cursors.slice(0, -1))}>较新记录</Button>
          <Button disabled={history.isError || !history.data?.nextBefore} onClick={() => { if (history.data?.nextBefore) setCursors([...cursors, history.data.nextBefore]); }}>更早记录</Button></Space>
      </>}
    </Drawer></>;
}
