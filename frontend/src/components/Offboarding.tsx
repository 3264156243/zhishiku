import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Modal, Select, Space, Spin, Table, Tag } from "antd";
import { api, json } from "../api";
import type { User } from "../api";

interface Person { id: number; displayName: string; username: string; enabled: boolean; version: number }
interface Asset { id: number; name: string; state: string; version: number }
interface Snapshot { source: Person; successor: Person | null; ownedTotal: number; libraries: Asset[] }

export default function Offboarding({ source, users, onClose }: { source: User; users: User[]; onClose: () => void }) {
  const { message, modal } = App.useApp(), cache = useQueryClient();
  const [successorId, setSuccessorId] = useState<number>();
  const [selected, setSelected] = useState<number[]>([]), [busy, setBusy] = useState(false), [error, setError] = useState("");
  const requestId = useRef(crypto.randomUUID());
  const snapshot = useQuery({
    queryKey: ["offboarding", source.id, successorId],
    queryFn: ({ signal }) => api<Snapshot>(`/admin/users/${source.id}/offboarding${successorId ? `?successorId=${successorId}` : ""}`, { signal }),
    gcTime: 0, staleTime: Infinity, retry: false, refetchOnWindowFocus: false,
  });
  const data = snapshot.isError ? undefined : snapshot.data;
  const ready = !!data?.successor && selected.length > 0 && !busy && !snapshot.isFetching;
  function resetSelection() { setSelected([]); requestId.current = crypto.randomUUID(); setError(""); }
  function close() {
    if (busy) return;
    if (selected.length) modal.confirm({ title: "关闭并放弃本次交接选择？", okText: "放弃选择", onOk: onClose });
    else onClose();
  }
  function submit() {
    if (!data || !data.successor || !ready) return;
    const libraries = data.libraries.filter(row => selected.includes(row.id)).map(row => ({ id: row.id, version: row.version }));
    modal.confirm({
      title: "确认交接并停用原账号？",
      content: `将${libraries.length}个活动知识库的负责人职责交给${data.successor.displayName}。原账号将停用，已选库的原成员授权将移除。未选知识库保留原负责人。`,
      okText: "确认交接并停用", okButtonProps: { danger: true },
      onOk: async () => {
        setBusy(true); setError("");
        try {
          const result = await api<{ replayed: boolean }>(`/admin/users/${source.id}/offboarding`, json("POST", {
            requestId: requestId.current, successorId: data.successor!.id,
            sourceVersion: data.source.version, successorVersion: data.successor!.version, libraries,
          }));
          await cache.invalidateQueries();
          message.success(result.replayed ? "该交接已处理，未重复执行，请核对账号当前状态" : "已完成交接并停用原账号");
          onClose();
        } catch (e) { setError((e as Error).message); }
        finally { setBusy(false); }
      },
    });
  }
  return <Modal title={`离职交接 · ${source.displayName}`} open centered width={820}
    styles={{ body: { maxHeight: "calc(100dvh - 240px)", overflowY: "auto" } }}
    onCancel={close} maskClosable={!busy} keyboard={!busy} closable={!busy}
    footer={<Space wrap><Button disabled={busy} onClick={close}>关闭</Button>
      <Button disabled={busy || snapshot.isFetching} onClick={() => { resetSelection(); void snapshot.refetch(); }}>重新读取</Button>
      <Button danger type="primary" disabled={!ready} loading={busy} onClick={submit}>交接并停用{selected.length ? `（${selected.length}个库）` : ""}</Button></Space>}>
    <p>每批选择1至20个活动知识库。接任人将获得这些库的负责人权限，库内受限文档继续按白名单授权。个人笔记和问答会话保留在原账号下。</p>
    <label style={{ display: "block", marginBottom: 16 }}>接任账号
      <Select aria-label="接任账号" showSearch optionFilterProp="label" placeholder="请选择已启用账号" style={{ width: "100%", marginTop: 6 }}
        disabled={busy} value={successorId} onChange={value => { setSuccessorId(value); resetSelection(); }}
        options={users.filter(user => user.enabled && user.id !== source.id).map(user => ({ value: user.id, label: `${user.displayName} / ${user.username}` }))} />
    </label>
    {error && <Alert type="error" showIcon message={error} />}
    {snapshot.isError && <Alert type="error" showIcon message={(snapshot.error as Error).message} />}
    {snapshot.isFetching ? <Spin aria-label="读取待交接知识库" /> : data && <>
      {!data.source.enabled && <Alert type="info" message="原账号已停用，本次继续交接所选知识库。" />}
      <p>原账号负责{data.ownedTotal}个库，当前已选{selected.length}个。未选库不会转交，原账号停用后仍可由管理员继续处理。</p>
      {data.ownedTotal > data.libraries.length && <Alert type="warning" message="当前显示最近200个知识库，其余库请在知识库管理中处理。" />}
      <Table<Asset> size="small" rowKey="id" dataSource={data.libraries} pagination={{ pageSize: 8, hideOnSinglePage: true }}
        rowSelection={{ selectedRowKeys: selected, getCheckboxProps: row => ({ disabled: busy || row.state !== "ACTIVE", "aria-label": `交接知识库：${row.name}` }), onChange: keys => {
          if (keys.length > 20) { message.warning("每批最多选择20个活动知识库"); return; }
          setSelected(keys as number[]); requestId.current = crypto.randomUUID(); setError("");
        } }} columns={[{ title: "知识库", dataIndex: "name" }, { title: "状态", width: 100, render: (_, row) => <Tag>{row.state === "ACTIVE" ? "活动" : row.state === "ARCHIVED" ? "已归档" : "已删除"}</Tag> }]} />
      <p className="muted">归档库需先恢复活动状态。原账号的历史署名与审计身份会保留，旧会话和API凭据会随停用失效。</p>
    </>}
  </Modal>;
}
