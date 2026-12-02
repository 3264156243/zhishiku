import { useEffect, useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Descriptions, Drawer, Input, Space, Spin, Table, Tag } from "antd";
import { api, json } from "../api";
import PurgeLedgerStatus from "./PurgeLedgerStatus";

type Plan = { documentVersion: number; holdVersion: number; fingerprint: string; title: string;
  earliestDeletionAt: string; serverTime: string; eligible: boolean; blockers: string[];
  logicalBytes: number; versions: { number: number; state: string; parseState: string; byteSize: number }[]; objects: number };
export type PurgeReceipt = { documentId: number; libraryId: number; actorName: string; reason: string;
  erasedAt: string; logicalBytes: number; versions: number; objects: number; completedObjects: number;
  pendingObjects: number; lastCode: string | null };
const time = (value: string) => new Date(value).toLocaleString("zh-CN");
const codes: Record<string,string> = { REFERENCED: "原件仍有其他有效引用，保留等待", RETENTION_HOLD: "保留保护阻止原件清理", OBJECT_UNVERIFIED: "原件未通过完整性或存储类型校验，已保留文件，请联系管理员核查", STORAGE_UNAVAILABLE: "原件存储暂不可用，将自动重试" };

export default function DocumentPurge({ documentId, receiptOnly, onClose, onChanged }: {
  documentId: number; receiptOnly: boolean; onClose: () => void; onChanged: () => Promise<void>;
}) {
  const { modal, message } = App.useApp();
  const [done, setDone] = useState(receiptOnly), [busy, setBusy] = useState(false);
  const [name, setName] = useState(""), [reason, setReason] = useState(""), [error, setError] = useState("");
  const requestId = useRef(crypto.randomUUID());
  const plan = useQuery({ queryKey: ["purge-plan", documentId], queryFn: ({ signal }) => api<Plan>(`/documents/${documentId}/purge-preview`, { signal }),
    enabled: !done, retry: false, gcTime: 0, refetchOnWindowFocus: false });
  const receipt = useQuery({ queryKey: ["purge-receipt", documentId], queryFn: ({ signal }) => api<PurgeReceipt>(`/documents/${documentId}/purge`, { signal }),
    enabled: done, retry: false, gcTime: 0, refetchInterval: done ? 5000 : false });
  const current = plan.isError ? undefined : plan.data;
  const dirty = !done && (name.length > 0 || reason.length > 0);
  useEffect(() => {
    const leave = (event: BeforeUnloadEvent) => { if (dirty || busy) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", leave); return () => window.removeEventListener("beforeunload", leave);
  }, [dirty, busy]);
  function close() {
    if (busy) return;
    if (dirty) modal.confirm({ title: "销毁确认尚未提交，确定关闭？", zIndex: 1600, okText: "放弃并关闭", cancelText: "继续填写", onOk: onClose });
    else onClose();
  }
  async function erase() {
    if (!current) return;
    setBusy(true); setError("");
    try {
      await api<PurgeReceipt>(`/documents/${documentId}/purge`, json("POST", {
        documentVersion: current.documentVersion, holdVersion: current.holdVersion, fingerprint: current.fingerprint,
        requestId: requestId.current, confirmation: name, reason,
      }));
      setDone(true); message.success("在线内容已销毁，请核对原件清理状态"); await onChanged();
    } catch (failure) {
      setError((failure as Error).message);
      // A lost response may follow a committed destruction. Reconcile; never auto-replay a write.
      try { await api<PurgeReceipt>(`/documents/${documentId}/purge`); setDone(true); await onChanged(); } catch { /* Preserve entered confirmation for a deliberate retry. */ }
    } finally { setBusy(false); }
  }
  const r = receipt.isError ? undefined : receipt.data;
  return <Drawer title={done ? "销毁回执" : "永久删除预演"} open onClose={close} width="min(640px, 100vw)" zIndex={1300} destroyOnHidden maskClosable={!dirty && !busy}>
    {done ? receipt.isError ? <Alert type="error" showIcon message="回执暂不可用，信息已隐藏" description={receipt.error.message}
      action={<Button onClick={() => void receipt.refetch()}>重新核对</Button>} /> : !r ? <Spin aria-label="正在核对销毁回执" /> : <Space direction="vertical" size="large" style={{ width: "100%" }}>
      <Alert type="success" showIcon message="在线内容已永久销毁，不能恢复" />
      <Tag color={r.pendingObjects ? "orange" : "green"}>{r.pendingObjects ? "原件清理未完成" : "本次原件清理完成"}</Tag>
      <PurgeLedgerStatus documentId={documentId} />
      <Descriptions column={1} bordered size="small" items={[
        { key: "id", label: "资料编号", children: r.documentId }, { key: "actor", label: "执行人", children: r.actorName },
        { key: "at", label: "销毁时间", children: time(r.erasedAt) }, { key: "reason", label: "销毁原因", children: <span style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>{r.reason}</span> },
        { key: "versions", label: "已清除版本", children: r.versions }, { key: "bytes", label: "已释放逻辑容量", children: `${r.logicalBytes.toLocaleString("zh-CN")} 字节` },
        { key: "objects", label: "原件清理", children: `${r.completedObjects} / ${r.objects} 项完成` },
      ]} />
      {r.pendingObjects > 0 && <><Alert type="info" showIcon message={r.lastCode ? codes[r.lastCode] ?? "原件清理等待重试" : "原件正在等待清理"} />
        <Button loading={busy} disabled={busy} onClick={async () => { setBusy(true); setError(""); try { await api(`/documents/${documentId}/purge/cleanup`, { method: "POST" }); await receipt.refetch(); } catch (failure) { setError((failure as Error).message); } finally { setBusy(false); } }}>重试一项原件清理</Button></>}
      <p style={{ color: "var(--text-muted)", margin: 0 }}>回执保留必要的操作记录。历史备份及个人会话、笔记中的既有副本按各自保留规则和来源约束处理，本次操作不会清理独立备份。</p>
      {error && <Alert type="error" message={error} />}
    </Space> : plan.isError ? <Alert type="error" showIcon message="预演暂不可用，信息已隐藏" description={plan.error.message}
      action={<Button onClick={() => void plan.refetch()}>重新预演</Button>} /> : !current ? <Spin aria-label="正在生成销毁预演" /> : <Space direction="vertical" size="large" style={{ width: "100%" }}>
      <Alert type="warning" showIcon message="永久删除将清除在线原件、正文、版本和文档附属内容，不能恢复"
        description="历史备份另行保留；本次只清理不再被其他资料引用的原件。提交时会重新检查30天保留期、读取及管理权限和保留冻结。" />
      <h3 style={{ margin: 0, overflowWrap: "anywhere" }}>{current.title}</h3>
      {!current.eligible && <Alert type="error" showIcon message="当前不能永久删除" description={<ul>{current.blockers.map(text => <li key={text}>{text}</li>)}</ul>} />}
      <Descriptions bordered column={1} size="small" items={[
        { key: "until", label: "最早销毁时间", children: time(current.earliestDeletionAt) },
        { key: "server", label: "服务器时间", children: time(current.serverTime) },
        { key: "bytes", label: "释放逻辑容量", children: `${current.logicalBytes.toLocaleString("zh-CN")} 字节` },
        { key: "objects", label: "待核查原件", children: `${current.objects} 项（共用原件将继续保留）` },
      ]} />
      <Table rowKey="number" size="small" dataSource={current.versions} pagination={false} scroll={{ x: 360, y: 180 }} columns={[
        { title: "清除版本", dataIndex: "number", render: n => `V${n}` }, { title: "大小", dataIndex: "byteSize", render: n => `${n} 字节` },
      ]} />
      <label>完整输入资料名称<Input aria-label="永久删除确认名称" value={name} disabled={busy} onChange={e => setName(e.target.value)} maxLength={200} /></label>
      <label>销毁原因<Input.TextArea aria-label="永久删除原因" value={reason} disabled={busy} onChange={e => setReason(e.target.value)} rows={3} maxLength={1000} showCount /></label>
      {error && <Alert type="error" showIcon message={error} />}
      <Space wrap><Button onClick={() => { setError(""); void plan.refetch(); }} disabled={busy}>重新预演</Button>
        <Button danger type="primary" disabled={busy || !current.eligible || name !== current.title || !reason.trim()} loading={busy} onClick={() => modal.confirm({ title: "确认永久删除这份资料？", content: "在线内容和文档附属内容将清除，不能再从回收站恢复。", zIndex: 1600, okText: "确认永久删除", okButtonProps: { danger: true }, cancelText: "返回核对", onOk: erase })}>提交永久删除</Button></Space>
    </Space>}
  </Drawer>;
}
