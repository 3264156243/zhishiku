import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Modal, Select, Space, Spin } from "antd";
import { api, json, ApiError } from "../api";
import type { User } from "../api";

interface Policy { version: number; libraryIds: number[]; libraries: { id: number; name: string }[] }

export default function ScopedAuditAccess({ user, close }: { user: User; close: () => void }) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [draft, setDraft] = useState<number[]>();
  const [busy, setBusy] = useState(false);
  const [conflict, setConflict] = useState(false);
  const policy = useQuery({ queryKey: ["audit-policy", user.id], queryFn: () => api<Policy>(`/admin/users/${user.id}/audit-access`), retry: false });
  function cancel() {
    if (busy) return;
    if (!draft) close();
    else modal.confirm({ title: "放弃未保存的审计权限修改？", okText: "放弃修改", cancelText: "继续编辑", onOk: close });
  }
  async function save() {
    if (!policy.data || policy.isError || busy || conflict) return;
    setBusy(true);
    try {
      await api(`/admin/users/${user.id}/audit-access`, json("PUT", { version: policy.data.version, libraryIds: draft ?? policy.data.libraryIds }));
      await cache.invalidateQueries({ queryKey: ["audit-scopes"] });
      await cache.invalidateQueries({ queryKey: ["audit-policy", user.id] });
      message.success("审计权限已保存"); close();
    } catch (error) { if (error instanceof ApiError && error.status === 409) setConflict(true); message.error((error as Error).message); }
    finally { setBusy(false); }
  }
  return <Modal title={`审计权限 · ${user.displayName}`} open onCancel={cancel} onOk={save} okText="保存审计权限" cancelText="取消" confirmLoading={busy} okButtonProps={{ disabled: !policy.data || policy.isError || draft === undefined || conflict }} maskClosable={!busy} closable={!busy} keyboard={!busy}>
    <p>允许查看所选库的回收、恢复、销毁及冻结记录，包含操作人和冻结原因。此权限可与已有职务叠加，不授予正文读取、下载或资料管理权限。</p>
    {conflict && <Alert type="warning" message="审计权限已在其他窗口变更，请重新加载后编辑" action={<Button onClick={() => modal.confirm({title: "放弃当前修改并加载最新权限？", okText: "重新加载权限", cancelText: "保留修改", onOk: async () => { setDraft(undefined); setConflict(false); await policy.refetch(); }})}>重新加载</Button>} />}
    {policy.isError ? <Alert type="error" message="权限配置暂不可用，已隐藏旧数据" action={<Button onClick={() => { setDraft(undefined); void policy.refetch(); }}>重新加载</Button>} /> : policy.isPending ? <Spin /> : <Space direction="vertical" style={{ width: "100%" }}>
      <label htmlFor="audit-library-scopes">可审计的知识库</label>
      <Select disabled={busy || conflict} id="audit-library-scopes" aria-label="可审计的知识库" mode="multiple" allowClear showSearch optionFilterProp="label" style={{ width: "100%" }} maxTagCount="responsive" placeholder="选择知识库；留空可撤销全部审计权限" value={draft ?? policy.data.libraryIds} onChange={setDraft} options={policy.data.libraries.map(l => ({ value: l.id, label: `${l.name}（${l.id}）` }))} />
      <span className="muted">最多授权200个库。候选展示前500个库及已授权库；清空后保存即撤销。</span>
    </Space>}
  </Modal>;
}
