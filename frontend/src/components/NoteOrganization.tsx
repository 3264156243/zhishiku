import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Input, List, Popconfirm, Select, Space, Tag } from "antd";
import { api, json } from "../api";
import "./NoteOrganization.css";

export type NoteGroup = { id: number; name: string; kind: "FOLDER" | "TAG"; version: number };
type Filing = { version: number; folderId: number | null; tagIds: number[] };
type Origin = { engine: string; strategy: string; generatedAt: string; evidence: { documentId: number; version: number; title: string; snippet: string }[] };

export function NoteGroupManager({ open, close, groups }: { open: boolean; close: () => void; groups: NoteGroup[] }) {
  const { message } = App.useApp(), cache = useQueryClient();
  const [kind, setKind] = useState<"FOLDER" | "TAG">("FOLDER");
  const [name, setName] = useState("");
  const [editing, setEditing] = useState<NoteGroup>();
  const [busy, setBusy] = useState(false);
  async function action(work: () => Promise<unknown>) {
    setBusy(true);
    try { await work(); setEditing(undefined); setName(""); }
    catch(e) { message.error((e as Error).message); }
    finally { await Promise.all([cache.invalidateQueries({ queryKey: ["note-groups"] }), cache.invalidateQueries({ queryKey: ["note-organization"] }), cache.invalidateQueries({ queryKey: ["note-search"] })]); setBusy(false); }
  }
  return <Drawer title="管理笔记分类" open={open} onClose={close} width="min(520px,100vw)" destroyOnHidden>
    <p>每人最多100个文件夹和100个标签。删除分类会保留笔记，文件夹为单层结构。</p>
    <div className="note-group-form">
      <Select aria-label="分类类型" value={kind} onChange={value => { setKind(value); setEditing(undefined); setName(""); }} options={[{ value: "FOLDER", label: "文件夹" }, { value: "TAG", label: "标签" }]} />
      <Input aria-label="分类名称" placeholder="输入分类名称" value={name} maxLength={60} onChange={e => setName(e.target.value)} />
      <Button type="primary" aria-label={editing ? "保存分类名称" : "创建分类"} disabled={busy || !name.trim()} loading={busy} onClick={() => action(() => editing ? api(`/note-groups/${editing.id}`, json("PUT", { name, version: editing.version })) : api("/note-groups", json("POST", { name, kind })))}>{editing ? "保存分类名称" : "创建分类"}</Button>
      {editing && <Button onClick={() => { setEditing(undefined); setName(""); }}>取消改名</Button>}
    </div>
    <List dataSource={groups.filter(g => g.kind === kind)} locale={{ emptyText: "还没有这种分类" }} renderItem={group => <List.Item actions={[
      <Button key="rename" type="link" disabled={busy} aria-label={`重命名分类：${group.name}`} onClick={() => { setEditing(group); setName(group.name); }}>改名</Button>,
      <Popconfirm key="remove" title={`删除${group.kind === "FOLDER" ? "文件夹" : "标签"}？`} description="笔记会保留，相关归类将被移除。" onConfirm={() => action(() => api(`/note-groups/${group.id}?version=${group.version}`, { method: "DELETE" }))}><Button type="link" danger disabled={busy} aria-label={`删除分类：${group.name}`}>删除</Button></Popconfirm>
    ]}>{group.name}</List.Item>} />
  </Drawer>;
}

export function NoteFiling({ noteId, groups }: { noteId: number; groups: NoteGroup[] }) {
  const { message } = App.useApp(), cache = useQueryClient();
  const current = useQuery({ queryKey: ["note-organization", noteId], queryFn: () => api<Filing>(`/notes/${noteId}/organization`), refetchInterval: 5000, retry: false });
  const [draft, setDraft] = useState<Filing>();
  const [busy, setBusy] = useState(false);
  if (current.isError) return <Alert type="error" message="归类读取失败" action={<Button onClick={() => current.refetch()}>重试归类</Button>} />;
  if (!current.data) return null;
  const value = draft ?? current.data;
  return <div className="note-filing">
    <label>所属文件夹<Select aria-label="笔记所属文件夹" allowClear placeholder="未归档" value={value.folderId ?? undefined} onChange={id => setDraft({ ...value, folderId: id ?? null })} options={groups.filter(g => g.kind === "FOLDER").map(g => ({ value: g.id, label: g.name }))} /></label>
    <label>笔记标签<Select aria-label="笔记标签" mode="multiple" allowClear maxCount={10} maxTagCount="responsive" placeholder="最多10个标签" value={value.tagIds} onChange={tagIds => setDraft({ ...value, tagIds })} options={groups.filter(g => g.kind === "TAG").map(g => ({ value: g.id, label: g.name }))} /></label>
    <Button disabled={!draft} loading={busy} onClick={async () => {
      setBusy(true);
      try { const result = await api<Filing>(`/notes/${noteId}/organization`, json("PUT", value)); cache.setQueryData(["note-organization", noteId], result); setDraft(undefined); await cache.invalidateQueries({ queryKey: ["note-search"] }); message.success("笔记归类已保存"); }
      catch(e) { message.error((e as Error).message); await current.refetch(); }
      finally { setBusy(false); }
    }}>保存归类</Button>
    {draft && <Button onClick={() => { setDraft(undefined); void current.refetch(); }}>放弃归类修改</Button>}
  </div>;
}

export function NoteSources({ noteId, read }: { noteId: number; read: (id: number) => void }) {
  const origin = useQuery({ queryKey: ["note-origin", noteId], queryFn: () => api<Origin>(`/notes/${noteId}/origin`), refetchInterval: 5000, retry: false, gcTime: 0 });
  if (origin.isError) return <Alert type="warning" message="来源当前不可用，旧引用已隐藏" action={<Button onClick={() => origin.refetch()}>重试来源</Button>} />;
  if (!origin.data) return null;
  return <section className="note-sources" aria-label="问答来源">
    <h3>问答来源</h3><Tag>{origin.data.engine === "mock-v1" ? "AI来源：模拟回答" : `AI生成 · ${origin.data.engine}`}</Tag><p>生成于 {new Date(origin.data.generatedAt).toLocaleString("zh-CN")}。引用失效或权限变化后，这篇笔记的正文、历史和导出会受限。</p>
    {!origin.data.evidence.length && <p>该历史转存记录没有保存资料引用。</p>}
    {origin.data.evidence.map(e => <div key={e.documentId}><Button type="link" onClick={() => read(e.documentId)}>{e.title}</Button><span>引用版本 {e.version} · 打开当前授权资料</span><p>{e.snippet}</p></div>)}
  </section>;
}
