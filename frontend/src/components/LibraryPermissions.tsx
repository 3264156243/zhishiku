import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Checkbox, Form, List, Modal, Popconfirm, Select, Space, Tag } from "antd";
import { api, json } from "../api";
import type { Library, Member } from "../api";

export interface PermissionDictionary { permissions: { key: string; label: string; description: string }[]; templates: { key: string; label: string; permissions: string[] }[] }
export default function LibraryPermissions({ library, open, onClose }: { library: Library; open: boolean; onClose: () => void }) {
  const cache = useQueryClient();
  const { message, modal } = App.useApp();
  const [form] = Form.useForm();
  const [search, setSearch] = useState("");
  const [busy, setBusy] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [editingUser, setEditingUser] = useState<number>();
  const readOnly = library.state !== "ACTIVE";
  const members = useQuery({ queryKey: ["members", library.id], queryFn: ({ signal }) => api<Member[]>(`/libraries/${library.id}/members`, { signal }), enabled: open, gcTime: 0, refetchInterval: open ? 5000 : false });
  const dictionary = useQuery({ queryKey: ["permission-dictionary"], queryFn: () => api<PermissionDictionary>("/library-permissions"), enabled: open });
  const candidates = useQuery({ queryKey: ["member-candidates", library.id, search], queryFn: ({ signal }) => api<{ userId: number; username: string; displayName: string }[]>(`/libraries/${library.id}/member-candidates?q=${encodeURIComponent(search)}`, { signal }), enabled: open && search.trim().length >= 2, gcTime: 0 });
  const people = members.isError ? [] : members.data ?? [];
  const labels = new Map(dictionary.data?.permissions.map(p => [p.key, p.label]));
  async function execute(action: () => Promise<unknown>, text: string, savedDraft = false) {
    setBusy(true);
    try { await action(); if (savedDraft) setDirty(false); await cache.invalidateQueries(); message.success(text); }
    catch (error) { message.error((error as Error).message); }
    finally { setBusy(false); }
  }
  function cancel() { if (busy) return; if (dirty) modal.confirm({ title: "放弃未保存的权限修改？", okText: "放弃修改", cancelText: "继续编辑", onOk: () => { setDirty(false); onClose(); } }); else onClose(); }
  function choose(userId: number) {
    if (editingUser === userId) return;
    const apply = () => { form.setFieldsValue({ userId, permissions: people.find(m => m.userId === userId)?.permissions ?? ["READ"] }); setEditingUser(userId); setDirty(false); };
    if (dirty) modal.confirm({ title: "放弃当前成员未保存的权限修改？", okText: "放弃并切换", cancelText: "继续编辑", onOk: apply, onCancel: () => form.setFieldValue("userId", editingUser) });
    else apply();
  }
  return <Modal className="library-permissions" title={`成员权限 · ${library.name}`} open={open} onCancel={cancel} footer={null} width={720} destroyOnHidden maskClosable={!dirty && !busy} afterClose={() => { form.resetFields(); setEditingUser(undefined); setSearch(""); setDirty(false); }}>
    <p className="muted">一个成员可同时拥有编辑、审核等多项权限。角色模板用于快速选择，最终以勾选的权限为准。</p>
    {(members.isError || dictionary.isError) && <Alert showIcon type="error" message="权限信息加载失败" action={<Button onClick={() => { void members.refetch(); void dictionary.refetch(); }}>重试</Button>} />}
    <List dataSource={people} loading={members.isFetching} renderItem={member => <List.Item actions={member.memberRole === "OWNER" ? [] : [
      <Button key="edit" size="small" disabled={busy || readOnly} onClick={() => choose(member.userId)}>编辑</Button>,
      <Popconfirm key="remove" title="撤销此成员的个人授权？" description="所在部门的共享授权仍按原设置生效。" onConfirm={() => execute(() => api(`/libraries/${library.id}/members/${member.userId}`, { method: "DELETE" }), "已撤销个人授权")}><Button size="small" danger disabled={busy || readOnly}>撤权</Button></Popconfirm>
    ]}><List.Item.Meta title={`${member.displayName} · ${member.username}`} description={!member.enabled ? "已停用" : member.memberRole === "OWNER" ? "负责人 · 通过交接负责人变更" : undefined} /><Space wrap size={3}>{(member.permissions ?? []).map(p => <Tag key={p}>{labels.get(p) ?? p}</Tag>)}</Space></List.Item>} />
    <Form form={form} layout="vertical" disabled={busy || readOnly || members.isError || dictionary.isError} initialValues={{ permissions: ["READ"] }} onValuesChange={changed => { if (!("userId" in changed)) setDirty(true); }} onFinish={values => execute(() => api(`/libraries/${library.id}/member-permissions`, json("PUT", values)), "成员权限已保存", true)}>
      <Form.Item label="企业成员" name="userId" rules={[{ required: true, message: "请选择成员" }]} extra="输入至少两个字符搜索姓名或账号">
        <Select showSearch filterOption={false} aria-label="企业成员" onSearch={setSearch} loading={candidates.isFetching} options={(search.trim().length >= 2 ? candidates.isError ? [] : candidates.data ?? [] : people).filter(m => !people.some(p => p.userId === m.userId && p.memberRole === "OWNER")).map(m => ({ value: m.userId, label: `${m.displayName} / ${m.username}` }))} onChange={choose} />
      </Form.Item>
      <Form.Item label="角色模板"><Space wrap>{dictionary.data?.templates.map(t => <Button key={t.key} size="small" onClick={() => { form.setFieldValue("permissions", t.permissions); setDirty(true); }}>{t.label}</Button>)}</Space></Form.Item>
      <Form.Item name="permissions" label="权限" rules={[{ validator: (_, value: string[] | undefined) => value?.includes("READ") ? Promise.resolve() : Promise.reject(new Error("访问授权必须包含阅读权限")) }]}>
        <Checkbox.Group className="permission-options" options={dictionary.data?.permissions.map(p => ({ value: p.key, label: <span title={p.description}>{p.label}</span> }))} />
      </Form.Item>
      <Button type="primary" htmlType="submit" loading={busy} disabled={busy || readOnly || !dictionary.data || dictionary.isError || members.isError}>保存授权</Button>
    </Form>
  </Modal>;
}
