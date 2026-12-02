import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Drawer,
  Empty,
  List,
  Select,
  Space,
  Tag,
} from "antd";
import { api, json, type Library, type Note } from "../api";
import { statuses } from "../labels";
import { hasPermission } from "../permissions";
import "./NoteSubmission.css";

type Submission = {
  documentId: number;
  libraryId: number;
  libraryName: string;
  noteVersion: number;
  status: string;
  submittedAt: string;
};
type Origin = {
  noteVersion: number;
  sourceBound: boolean;
  writingBound?: boolean;
  engine: string | null;
  generatedAt: string | null;
  evidence: {
    documentId: number;
    title: string;
    version: number;
    snippet: string;
  }[];
};

export function NoteSubmission({
  note,
  save,
  read,
  disabled,
}: {
  note: Note;
  save: () => Promise<Note | undefined>;
  read: (id: number) => void;
  disabled: boolean;
}) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [open, setOpen] = useState(false);
  const [library, setLibrary] = useState<number>();
  const [busy, setBusy] = useState(false);
  const libraries = useQuery({
    queryKey: ["libraries"],
    queryFn: () => api<Library[]>("/libraries"),
    enabled: open,
    refetchInterval: open ? 5000 : false,
    retry: false,
  });
  const submissions = useQuery({
    queryKey: ["note-submissions", note.id],
    queryFn: () => api<Submission[]>(`/notes/${note.id}/submissions`),
    enabled: open,
    refetchInterval: open ? 5000 : false,
    retry: false,
    gcTime: 0,
  });
  const targets = libraries.isError
    ? []
    : (libraries.data ?? []).filter(
        (l) => l.state === "ACTIVE" && hasPermission(l, "EDIT"),
      );

  async function submit() {
    if (!library) return;
    setBusy(true);
    try {
      const saved = await save();
      if (!saved || saved.id !== note.id)
        throw new Error("笔记已切换，请重新提交");
      const submitted = await api<Submission>(
        `/notes/${note.id}/submissions`,
        json("POST", { version: saved.version, libraryId: library }),
      );
      await Promise.all([
        cache.invalidateQueries({ queryKey: ["note-submissions", note.id] }),
        cache.invalidateQueries({ queryKey: ["documents"] }),
      ]);
      if (submitted.status === "PENDING") {
        message.success("已提交，请由另一位有审核权限的成员审核");
      } else {
        message.info("该版本已有入库记录，可打开资料查看或重新送审");
      }
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <Button disabled={disabled} onClick={() => setOpen(true)}>
        提交到知识库
      </Button>
      <Drawer
        title="提交笔记到知识库"
        open={open}
        onClose={() => setOpen(false)}
        width="min(560px,100vw)"
        destroyOnHidden
      >
        <p>
          提交会保存当前笔记，生成独立的资料快照，交由另一位有审核权限的成员审核。
        </p>
        {note.origin === "CONVERSATION" && (
          <Alert
            type="info"
            showIcon
            message="入库后继续绑定来源权限"
            description="阅读者和审核者需要同时具备原资料的访问权限。来源撤权、到期或版本变化后，入库资料及历史版本会受限。"
          />
        )}
        {libraries.isError && (
          <Alert
            type="error"
            message="知识库读取失败"
            action={
              <Button onClick={() => libraries.refetch()}>重试知识库</Button>
            }
          />
        )}
        <div className="note-submission-form">
          <label htmlFor={`note-target-${note.id}`}>目标知识库</label>
          <Select
            id={`note-target-${note.id}`}
            aria-label="笔记提交目标知识库"
            placeholder="选择可编辑的活动知识库"
            value={library}
            onChange={setLibrary}
            loading={libraries.isFetching}
            options={targets.map((l) => ({ value: l.id, label: l.name }))}
          />
          <Button
            type="primary"
            loading={busy}
            disabled={disabled || !targets.some((l) => l.id === library)}
            onClick={() => void submit()}
          >
            保存并提交审核
          </Button>
        </div>
        <h3>入库记录</h3>
        {submissions.isError ? (
          <Alert
            type="error"
            message="入库记录当前不可用"
            action={
              <Button onClick={() => submissions.refetch()}>
                重试入库记录
              </Button>
            }
          />
        ) : (
          <List
            loading={submissions.isLoading}
            dataSource={submissions.data ?? []}
            locale={{
              emptyText: <Empty description="还没有可查看的入库记录" />,
            }}
            renderItem={(item) => (
              <List.Item
                actions={[
                  <Button key="read" onClick={() => read(item.documentId)}>
                    查看审核资料
                  </Button>,
                ]}
              >
                <List.Item.Meta
                  title={
                    <Space wrap>
                      <span>{item.libraryName}</span>
                      <Tag>{statuses[item.status] ?? item.status}</Tag>
                    </Space>
                  }
                  description={`笔记版本 ${item.noteVersion} · ${new Date(item.submittedAt).toLocaleString("zh-CN")}`}
                />
              </List.Item>
            )}
          />
        )}
      </Drawer>
    </>
  );
}

export function DocumentNoteOrigin({
  documentId,
  read,
  expected = false,
}: {
  documentId: number;
  read: (id: number) => void;
  expected?: boolean;
}) {
  const origin = useQuery({
    queryKey: ["document-note-origin", documentId],
    queryFn: async ({ signal }) => (await api<Origin | null>(`/documents/${documentId}/note-origin`, {
      signal: AbortSignal.any([signal, AbortSignal.timeout(8000)]),
    })) ?? null,
    refetchInterval: 5000,
    refetchOnMount: "always",
    retry: false,
    gcTime: 0,
  });
  if (origin.isError)
    return <Alert type="warning" showIcon message="暂时无法核对入库来源"
      action={<Button size="small" onClick={() => void origin.refetch()}>重试</Button>} />;
  if (!origin.isFetchedAfterMount || origin.isPending)
    return expected ? <p role="status">正在核对来源权限…</p> : null;
  if (!origin.data) return expected ? <Empty description="当前没有可用的入库来源" /> : null;
  const value = origin.data;
  const kind = value.engine === "mock-v1" ? "模拟回答" : "AI 生成";
  const title = value.writingBound
    ? "AI 写作笔记入库"
    : value.sourceBound ? `问答笔记入库 · ${kind}` : "个人笔记入库";
  return (
    <section className="document-note-origin" aria-label="笔记入库来源">
      <strong>{title}</strong>
      <p className="muted">送审自笔记 V{value.noteVersion}{value.engine && ` · ${value.engine}`}</p>
      {value.generatedAt && <p className="muted">生成于 <time dateTime={value.generatedAt}>{new Date(value.generatedAt).toLocaleString("zh-CN")}</time></p>}
      {value.sourceBound && <p className="muted">查看和发布都须满足原资料的权限、有效期及引用版本约束。</p>}
      {value.evidence.length > 0 && <ul className="note-origin-evidence">
        {value.evidence.map((source, index) => (
          <li key={`${source.documentId}:${source.version}:${index}`}>
            <Button type="link" onClick={() => read(source.documentId)}>{source.title}</Button>
            <span className="muted">引用版本 V{source.version}</span>
            {source.snippet && <blockquote>{source.snippet}</blockquote>}
          </li>
        ))}
      </ul>}
    </section>
  );
}
