import { NoteFiling, NoteGroupManager, NoteSources, type NoteGroup } from "../components/NoteOrganization";
import { NoteSubmission } from "../components/NoteSubmission";
import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  App,
  Alert,
  Button,
  Drawer,
  Empty,
  Input,
  List,
  Popconfirm,
  Space,
  Select,
  Tag,
} from "antd";
import {
  FileTextOutlined,
  HistoryOutlined,
  PlusOutlined,
} from "@ant-design/icons";
import { ApiError, api, json } from "../api";
import type { Note, NoteRevision } from "../api";
import { useNoteEditor } from "./useNoteEditor";
import { NoteMarkdownEditor } from "../components/NoteMarkdownEditor";

export default function Notes({
  onDirtyChange, read,
}: {
  read: (id: number) => void;
  onDirtyChange: (value: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const notes = useQuery({
    queryKey: ["notes"],
    queryFn: () => api<Note[]>("/notes"), refetchInterval: 5000,
  });
  const editor = useNoteEditor();
  const [transitioning, setTransitioning] = useState(false);
  const [noteQuery, setNoteQuery] = useState("");
  const [folderFilter, setFolderFilter] = useState<number>();
  const [tagFilter, setTagFilter] = useState<number>();
  const [manageOpen, setManageOpen] = useState(false);
  const groups = useQuery({ queryKey: ["note-groups"], queryFn: () => api<NoteGroup[]>("/note-groups"), refetchInterval: 5000, retry: false });
  const hasFilter=!!noteQuery.trim() || folderFilter!==undefined || tagFilter!==undefined;
  const params = new URLSearchParams({ q: noteQuery });
  if(folderFilter!==undefined) params.set("folderId", String(folderFilter));
  if(tagFilter!==undefined) params.set("tagId", String(tagFilter));
  const noteSearch = useQuery({ queryKey: ["note-search", noteQuery, folderFilter, tagFilter], queryFn: ({ signal }) => api<Note[]>(`/notes/search?${params}`, { signal }), enabled: hasFilter, refetchInterval: 5000, gcTime: 0, retry: false });
  const visibleNotes = hasFilter ? (noteSearch.isError ? [] : noteSearch.data ?? []) : (notes.isError ? [] : notes.data ?? []);
  const selected = useQuery({ queryKey: ["note-detail", editor.draft?.id], queryFn: () => api<Note>(`/notes/${editor.draft!.id}`), enabled: !!editor.draft, refetchInterval: 5000, gcTime: 0, retry: false });
  const selectedSafe = !!selected.data && !selected.isError && !selected.data.restricted;
  useEffect(() => {
    if(selected.data && editor.draft && selected.data.id === editor.draft.id && !!selected.data.restricted !== !!editor.draft.restricted) editor.load(selected.data);
  }, [selected.data, editor.draft, editor.load]);
  const [exporting, setExporting] = useState(false);
  async function exportMarkdown() {
    if (!editor.draft) return;
    const targetId = editor.draft.id;
    setExporting(true);
    try {
      const saved = selected.data?.masked ? selected.data : await editor.flush();
      if (saved && saved.id !== targetId) throw new Error("笔记已切换，请重新导出");
      const response = await fetch(`/api/notes/${targetId}/export?version=${saved?.version ?? editor.draft.version}`, { credentials: "same-origin", cache: "no-store" });
      if (!response.ok) { const error = await response.json().catch(() => ({})); throw new Error(error.message ?? "导出未完成，请刷新后重试"); }
      const url = URL.createObjectURL(await response.blob());
      const anchor = document.createElement("a"); anchor.href = url; anchor.download = response.headers.get("Content-Disposition")?.match(/filename\*=UTF-8''([^;]+)/i)?.[1] ? decodeURIComponent(response.headers.get("Content-Disposition")!.match(/filename\*=UTF-8''([^;]+)/i)![1]) : `笔记-${editor.draft.id}.md`; anchor.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { message.error((e as Error).message); }
    finally { setExporting(false); }
  }
  const [historyOpen, setHistoryOpen] = useState(false);
  const [preview, setPreview] = useState<Note>();
  const restoring = useRef(false);
  const restoreAttempt = useRef<{ id: number; targetVersion: number; currentVersion: number; key: string }>(undefined);
  const history = useQuery({
    queryKey: ["note-history", editor.draft?.id],
    queryFn: () => api<NoteRevision[]>(`/notes/${editor.draft!.id}/history`),
    enabled: historyOpen && !!editor.draft,
  });

  useEffect(() => {
    onDirtyChange(editor.dirty || editor.saving);
    return () => onDirtyChange(false);
  }, [editor.dirty, editor.saving, onDirtyChange]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (editor.dirty || editor.saving) event.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [editor.dirty, editor.saving]);

  function select(note: Note) {
    if (editor.dirty || editor.saving) {
      modal.confirm({
        title: "保存当前修改后切换笔记？",
        okText: "保存并切换",
        cancelText: "继续编辑",
        onOk: async () => {
          setTransitioning(true);
          try {
            await editor.flush();
            editor.load(note);
          } catch (error) {
            message.error((error as Error).message);
            throw error;
          } finally {
            setTransitioning(false);
          }
        },
      });
    } else editor.load(note);
  }

  async function create() {
    setTransitioning(true);
    try {
      await editor.flush();
      const result = await api<{ id: number }>(
        "/notes",
        json("POST", { title: "未命名笔记", content: "", version: 0 }),
      );
      editor.load({
        id: result.id,
        title: "未命名笔记",
        content: "",
        version: 0,
      });
      await cache.invalidateQueries({ queryKey: ["notes"] });
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setTransitioning(false);
    }
  }

  async function openHistory() {
    try {
      await editor.flush();
      setPreview(undefined);
      setHistoryOpen(true);
      await cache.invalidateQueries({
        queryKey: ["note-history", editor.draft?.id],
      });
    } catch (error) {
      message.error((error as Error).message);
    }
  }

  async function restoreHistory(targetVersion: number) {
    if (!editor.draft || !selectedSafe || restoring.current || editor.composing) return;
    const id = editor.draft.id;
    restoring.current = true;
    setTransitioning(true);
    try {
      let attempt = restoreAttempt.current;
      if (attempt?.id !== id || attempt.targetVersion !== targetVersion) {
        const base = await editor.flush();
        if (!base || base.id !== id) return;
        attempt = { id, targetVersion, currentVersion: base.version, key: crypto.randomUUID() };
        restoreAttempt.current = attempt;
      }
      const receipt = await api<Note>(`/notes/${id}/restore`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "Idempotency-Key": attempt.key },
        body: JSON.stringify({ currentVersion: attempt.currentVersion, targetVersion }),
      });
      const latest = await api<Note>(`/notes/${id}`);
      editor.load(latest);
      setPreview(undefined);
      restoreAttempt.current = undefined;
      await cache.invalidateQueries();
      message.success(latest.version > receipt.version ? "恢复已完成，已显示当前最新版本" : "历史内容已恢复为新版本");
    } catch (error) {
      if (error instanceof ApiError && [400, 401, 403, 404, 409].includes(error.status))
        restoreAttempt.current = undefined;
      message.error((error as Error).message);
    } finally {
      restoring.current = false;
      setTransitioning(false);
    }
  }

  function exportDraft() {
    if (!editor.draft) return;
    const url = URL.createObjectURL(
      new Blob([editor.draft.content], { type: "text/plain;charset=utf-8" }),
    );
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = "笔记草稿.txt";
    anchor.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  async function removeNote() {
    if(!editor.draft)return;
    setTransitioning(true);
    try {
      const saved = selected.data?.restricted ? selected.data : await editor.flush();
      await api(`/notes/${editor.draft.id}?version=${saved?.version ?? editor.draft.version}`, { method: "DELETE" });
      editor.clear(); setHistoryOpen(false); setPreview(undefined);
      await Promise.all([cache.invalidateQueries({ queryKey: ["notes"] }),cache.invalidateQueries({ queryKey: ["note-search"] })]);
    } catch(e) { message.error((e as Error).message); }
    finally { setTransitioning(false); }
  }

  return (
    <>
      <div className="toolbar">
        <p className="muted">停止输入后自动保存，历史版本可随时预览和恢复。</p>
        <Button
          icon={<PlusOutlined aria-hidden />}
          onClick={create}
          loading={transitioning}
          disabled={editor.composing}
        >
          新建笔记
        </Button>
      </div>
      {notes.isError && (
        <Alert type="error" message={(notes.error as Error).message} />
      )}
      {groups.isError && <Alert type="error" message="分类读取失败，旧分类已隐藏" action={<Button onClick={() => groups.refetch()}>重试分类</Button>} />}
      <NoteGroupManager open={manageOpen} close={() => setManageOpen(false)} groups={groups.isError ? [] : groups.data ?? []} />
      <div className="notes-layout">
        <div className="notes-list">
          <div className="note-filters">
            <Select aria-label="按文件夹筛选笔记" allowClear placeholder="全部文件夹" value={folderFilter} onChange={setFolderFilter} options={[{ value: 0, label: "未归档" }, ...(groups.isError ? [] : groups.data ?? []).filter(g => g.kind === "FOLDER").map(g => ({ value: g.id, label: g.name }))]} />
            <Select aria-label="按标签筛选笔记" allowClear placeholder="全部标签" value={tagFilter} onChange={setTagFilter} options={(groups.isError ? [] : groups.data ?? []).filter(g => g.kind === "TAG").map(g => ({ value: g.id, label: g.name }))} />
            <Space wrap><Button onClick={() => setManageOpen(true)}>管理分类</Button><Button onClick={() => { setFolderFilter(undefined); setTagFilter(undefined); setNoteQuery(""); }}>清除笔记筛选</Button></Space>
          </div>
          <Input.Search aria-label="检索我的笔记" placeholder="按标题或正文检索笔记" value={noteQuery} onChange={e => setNoteQuery(e.target.value)} allowClear />
          {noteSearch.isError && hasFilter && <Alert type="error" message="笔记检索失败，请调整关键词重试" />}
          {visibleNotes.map((note) => (
            <button
              key={note.id}
              disabled={transitioning}
              onClick={() => select(note)}
              className={
                editor.draft?.id === note.id ? "note-item active" : "note-item"
              }
            >
              <FileTextOutlined aria-hidden />
              <strong>{note.title}</strong>
              <small>{note.content.slice(0, 50) || "尚无内容"}</small>
            </button>
          ))}
          {!visibleNotes.length && <Empty description={hasFilter ? "没有匹配的笔记" : "还没有笔记"} />}
        </div>
        <div className="note-editor">
          {selectedSafe && selected.data?.masked ? <section className="note-history-preview">
            <Alert type="info" message="内容已脱敏，仅可阅读和导出脱敏文本。" />
            <Button loading={exporting} onClick={() => void exportMarkdown()}>导出脱敏 Markdown</Button>
            <h3>{selected.data.title}</h3>
            <pre className="document-content">{selected.data.content}</pre>
          </section> : <>
          {editor.draft && !selectedSafe ? <div className="note-access-message"><Alert type="warning" message={selected.isPending ? "正在核对笔记权限…" : "笔记当前不可用，正文和历史已隐藏"} description="来源失权、失效或发生版本变化时，转存笔记会受限。可重试或删除自己的笔记。" action={<Button onClick={() => selected.refetch()}>重试笔记</Button>} />{selected.data?.restricted && <Popconfirm title="删除这篇笔记及历史？" onConfirm={removeNote}><Button danger disabled={editor.saving} loading={transitioning}>删除笔记</Button></Popconfirm>}</div> : editor.draft ? (
            <>
              <div className="note-toolbar">
                <span className="muted">
                  {editor.saving
                    ? "正在保存…"
                    : editor.dirty
                      ? "尚未保存"
                      : `已保存 · V${editor.draft.version}${selected.data?.updatedAt
                          ? ` · ${new Date(selected.data.updatedAt).toLocaleString("zh-CN")}` : ""}`}
                  {" · 私人笔记"}
                </span>
                <Space wrap>
                  <NoteSubmission key={`submission-${editor.draft.id}`} note={editor.draft} save={editor.flush} read={read} disabled={transitioning || editor.saving || editor.conflict || editor.composing} />
                  <Popconfirm title="删除这篇笔记及历史？" description="删除后无法恢复。" onConfirm={removeNote}><Button danger disabled={editor.saving || transitioning}>删除笔记</Button></Popconfirm>
                  <Button loading={exporting} disabled={transitioning || editor.conflict || editor.composing} onClick={() => void exportMarkdown()}>导出Markdown</Button>
                  <Button
                    icon={<HistoryOutlined aria-hidden />}
                    onClick={openHistory}
                    disabled={editor.composing}
                  >
                    历史版本
                  </Button>
                  <Button
                    type="primary"
                    onClick={async () => {
                      try {
                        await editor.flush();
                        message.success("笔记已保存");
                      } catch (error) {
                        message.error((error as Error).message);
                      }
                    }}
                    loading={editor.saving}
                    disabled={!editor.dirty || editor.conflict || editor.composing}
                  >
                    保存笔记
                  </Button>
                </Space>
              </div>
              {editor.error && (
                <Alert
                  type="error"
                  showIcon
                  message={editor.error}
                  description="当前编辑内容已保留。可导出草稿后，加载服务器上的最新版本。"
                  action={
                    <Space direction="vertical">
                      <Button onClick={exportDraft}>导出当前草稿</Button>
                      <Popconfirm
                        title="放弃当前修改并加载服务器版本？"
                        onConfirm={async () => {
                          try {
                            const note = await api<Note>(`/notes/${editor.draft!.id}`);
                            if (note) editor.load(note);
                          } catch (error) {
                            message.error((error as Error).message);
                          }
                        }}
                      >
                        <Button>加载服务器版本</Button>
                      </Popconfirm>
                    </Space>
                  }
                />
              )}
              <NoteFiling key={`filing-${editor.draft.id}`} noteId={editor.draft.id} groups={groups.isError ? [] : groups.data ?? []} />
              <Input
                aria-label="笔记标题"
                className="note-title"
                disabled={transitioning}
                maxLength={200}
                value={editor.draft.title}
                onCompositionStart={() => editor.compositionChange(true)}
                onCompositionEnd={() => editor.compositionChange(false)}
                onChange={(event) => editor.edit({ title: event.target.value })}
              />
              <NoteMarkdownEditor key={editor.draft.id} content={editor.draft.content}
                disabled={transitioning} composing={editor.composing}
                onCompositionChange={editor.compositionChange}
                onChange={content => editor.edit({ content })} />
              {editor.draft.origin === "CONVERSATION" && <NoteSources key={`sources-${editor.draft.id}`} noteId={editor.draft.id} read={read} />}
            </>
          ) : (
            <div className="empty-panel">
              <FileTextOutlined aria-hidden />
              <h3>留住值得记录的内容</h3>
              <p>选择一篇笔记，或新建笔记开始书写。</p>
            </div>
          )}
          </>}
        </div>
      </div>
      <Drawer
        title="笔记历史版本"
        open={historyOpen && selectedSafe && !selected.data?.masked}
        onClose={() => setHistoryOpen(false)}
        width="min(650px,100vw)"
        destroyOnHidden
      >
        {history.isError && (
          <Alert type="error" message={(history.error as Error).message} />
        )}
        <List
          loading={history.isLoading}
          dataSource={history.isError ? [] : history.data}
          renderItem={(revision) => (
            <List.Item
              actions={[
                <Button
                  key="preview"
                  type="link"
                  onClick={async () => {
                    try {
                      setPreview(
                        await api<Note>(
                          `/notes/${editor.draft!.id}/history/${revision.version}`,
                        ),
                      );
                    } catch (error) {
                      message.error((error as Error).message);
                    }
                  }}
                >
                  预览
                </Button>,
                <Popconfirm
                  key="restore"
                  title={`将版本 ${revision.version} 恢复为一个新版本？`}
                  onConfirm={() => restoreHistory(revision.version)}
                >
                  <Button type="link" disabled={transitioning}>恢复此版本</Button>
                </Popconfirm>,
              ]}
            >
              <List.Item.Meta
                title={
                  <Space>
                    <Tag>版本 {revision.version}</Tag>
                    {revision.title}
                  </Space>
                }
                description={new Date(revision.createdAt).toLocaleString(
                  "zh-CN",
                )}
              />
            </List.Item>
          )}
        />
        {preview && (
          <section className="note-history-preview">
            <h3>{preview.title}</h3>
            <p className="muted">版本 {preview.version}</p>
            <article className="document-content">
              {preview.content || "此版本正文为空"}
            </article>
          </section>
        )}
      </Drawer>
    </>
  );
}
