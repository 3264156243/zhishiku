import { useEffect, useRef, useState } from "react";
import { Alert, App, Button, Drawer, List, Progress, Space, Tag, Upload } from "antd";
import { UploadOutlined } from "@ant-design/icons";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, ApiError, json } from "../api";
import "./UploadPanel.css";
import WebCapture from "./WebCapture";

interface Session {
  id: string;
  filename: string;
  byteSize: number;
  sha256: string;
  chunkSize: number;
  chunkCount: number;
  received: number[];
  state: string;
  expiresAt: string;
}
interface Job {
  key: string;
  file: File;
  state: "QUEUED" | "HASHING" | "UPLOADING" | "PAUSED" | "FAILED" | "DONE" | "DUPLICATE" | "SKIPPED";
  progress: number;
  sha?: string;
  sessionId?: string;
  error?: string;
  documentId?: number;
}
const accept = ".txt,.md,.pdf,.docx,.xlsx,.pptx,.png,.jpg,.jpeg";
const labels = {
  QUEUED: "排队中",
  HASHING: "校验文件",
  UPLOADING: "上传中",
  PAUSED: "已暂停",
  FAILED: "上传失败",
  DONE: "已导入",
  DUPLICATE: "内容重复",
  SKIPPED: "已跳过",
};

async function hash(data: ArrayBuffer) {
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest), (value) =>
    value.toString(16).padStart(2, "0"),
  ).join("");
}

export default function UploadPanel({
  libraryId,
  writable,
  read,
}: {
  libraryId: number;
  writable: boolean;
  read: (id: number) => void;
}) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [open, setOpen] = useState(false);
  const active = useRef<
    { key: string; controller: AbortController } | undefined
  >(undefined);
  const paused = useRef(new Set<string>());
  const mounted = useRef(true);
  const sessions = useQuery({
    queryKey: ["uploads", libraryId],
    queryFn: () => api<Session[]>(`/libraries/${libraryId}/uploads`),
    refetchInterval: 10000,
  });
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      active.current?.controller.abort();
    };
  }, []);
  function patch(key: string, changes: Partial<Job>) {
    if (mounted.current)
      setJobs((current) =>
        current.map((job) => (job.key === key ? { ...job, ...changes } : job)),
      );
  }
  useEffect(() => {
    if (active.current || !writable) return;
    const job = jobs.find((item) => item.state === "QUEUED");
    if (!job) return;
    const controller = new AbortController();
    active.current = { key: job.key, controller };
    const signal = controller.signal;
    void (async () => {
      try {
        patch(job.key, { state: "HASHING", error: undefined });
        const sha = job.sha ?? (await hash(await job.file.arrayBuffer()));
        patch(job.key, { sha });
        signal.throwIfAborted();
        const session = job.sessionId
          ? await api<Session>(`/uploads/${job.sessionId}`, { signal })
          : await api<Session>(`/libraries/${libraryId}/uploads`, {
              ...json("POST", {
                filename: job.file.name,
                byteSize: job.file.size,
                sha256: sha,
              }),
              signal,
            });
        patch(job.key, { sessionId: session.id });
        await cache.invalidateQueries({ queryKey: ["libraries"] });
        if (
          session.sha256 !== sha ||
          session.byteSize !== job.file.size ||
          session.filename !== job.file.name
        )
          throw new Error("原文件与已上传分片不匹配，请选择同一份原文件");
        if (session.state !== "OPEN" && session.state !== "COMPLETED")
          throw new Error("上传已取消或过期，请重新导入");
        let completed = session.received.length;
        patch(job.key, {
          state: "UPLOADING",
          progress: Math.floor((completed / session.chunkCount) * 100),
        });
        if (session.state === "OPEN") {
          const received = new Set(session.received);
          for (let index = 0; index < session.chunkCount; index++) {
            signal.throwIfAborted();
            if (received.has(index)) continue;
            const chunk = job.file.slice(
              index * session.chunkSize,
              (index + 1) * session.chunkSize,
            );
            const chunkSha = await hash(await chunk.arrayBuffer());
            signal.throwIfAborted();
            await api(`/uploads/${session.id}/chunks/${index}`, {
              method: "PUT",
              headers: {
                "Content-Type": "application/octet-stream",
                "X-Chunk-SHA256": chunkSha,
              },
              body: chunk,
              signal,
            });
            completed++;
            patch(job.key, {
              progress: Math.floor((completed / session.chunkCount) * 100),
            });
          }
        }
        const completedDocument = await api<{ id: number }>(`/uploads/${session.id}/complete`, {
          method: "POST",
          signal,
        });
        patch(job.key, { state: "DONE", progress: 100, documentId: completedDocument.id });
        await cache.invalidateQueries();
        message.success({
          key: "upload-complete",
          content: `${job.file.name}已导入为草稿`,
        });
      } catch (failure) {
        if (signal.aborted || paused.current.has(job.key))
          patch(job.key, { state: "PAUSED" });
        else
          patch(job.key, {
            state: failure instanceof ApiError && failure.code === "DUPLICATE_CONTENT" ? "DUPLICATE" : "FAILED",
            error: (failure as Error).message,
          });
      } finally {
        active.current = undefined;
        if (mounted.current) setJobs((current) => [...current]);
      }
    })();
  }, [jobs, writable, libraryId, cache, message]);

  function choose(file: File, session?: Session) {
    if (!file.size || file.size > 100 * 1024 * 1024) {
      message.error("单文件须非空且不超过100MiB");
      return;
    }
    if (
      session &&
      (session.filename !== file.name || session.byteSize !== file.size)
    ) {
      message.error("请选择名称和大小均匹配的原文件");
      return;
    }
    setJobs((current) => {
      if (
        current.some(
          (job) =>
            !["DONE", "SKIPPED"].includes(job.state) &&
            job.file.name === file.name &&
            job.file.size === file.size,
        )
      )
        return current;
      return [
        ...current,
        {
          key: crypto.randomUUID(),
          file,
          state: "QUEUED",
          progress: 0,
          sessionId: session?.id,
        },
      ];
    });
  }
  async function cancelSession(id: string) {
    await api(`/uploads/${id}`, { method: "DELETE" });
    await cache.invalidateQueries();
  }
  async function skip(job: Job) {
    try {
      if (job.sessionId) await cancelSession(job.sessionId);
      patch(job.key, { state: "SKIPPED", error: undefined, progress: 0 });
    } catch (failure) { message.error((failure as Error).message); }
  }
  async function remove(job: Job) {
    if (active.current?.key === job.key) {
      paused.current.add(job.key);
      active.current.controller.abort();
      return;
    }
    try {
      let id = job.sessionId;
      if (!id && job.sha) {
        const session = await api<Session>(
          `/libraries/${libraryId}/uploads`,
          json("POST", {
            filename: job.file.name,
            byteSize: job.file.size,
            sha256: job.sha,
          }),
        );
        id = session.id;
      }
      if (id) await cancelSession(id);
      setJobs((current) => current.filter((item) => item.key !== job.key));
    } catch (failure) {
      message.error((failure as Error).message);
    }
  }
  const resumable = (sessions.data ?? []).filter(
    (session) => !jobs.some((job) => job.sessionId === session.id),
  );
  return (
    <div className="upload-panel">
      <Space wrap>
      <Button type={writable ? "primary" : "default"} icon={<UploadOutlined aria-hidden />} onClick={() => setOpen(true)}>{writable ? "导入资料" : "上传记录"}</Button>
      {writable && <WebCapture libraryId={libraryId} read={read} />}
      </Space>
      <Drawer title={writable ? "导入资料" : "上传记录"} open={open} onClose={() => setOpen(false)} width="min(720px, 100vw)" className="upload-drawer">
      <p className="muted">关闭面板后继续上传。切换页面后，可返回知识库选择原文件续传。上传后的处理与审核进度可在资料中查看。</p>
      {writable ? (
        <Space wrap>
          <Upload
            multiple
            accept={accept}
            showUploadList={false}
            disabled={!writable}
            beforeUpload={(file, batch) => {
              if (batch.length > 20) {
                if (file === batch[0]) message.error("单次最多选择20份资料");
                return false;
              }
              choose(file);
              return false;
            }}
          >
            <Button
              type="primary"
              disabled={!writable}
              icon={<UploadOutlined aria-hidden />}
            >
              选择文件
            </Button>
          </Upload>
          <span className="muted">
            单次最多20份，每份不超过100MiB。暂停后可续传，刷新后需重新选择原文件。
          </span>
        </Space>
      ) : (
        <Alert type="info" message="归档库可查看或取消未完成上传。" />
      )}
      {sessions.isError && (
        <Alert type="error" message={(sessions.error as Error).message} />
      )}
      {!!jobs.length && (
        <p role="status" aria-label="导入统计">
          共 {jobs.length} 份，已导入 {jobs.filter(job => job.state === "DONE").length}，
          失败 {jobs.filter(job => job.state === "FAILED").length}，
          {jobs.some(job => job.state === "SKIPPED") && <>已跳过 {jobs.filter(job => job.state === "SKIPPED").length}，</>}
          待完成 {jobs.filter(job => !["DONE", "FAILED", "SKIPPED"].includes(job.state)).length}
        </p>
      )}
      {!!jobs.length && (
        <List
          size="small"
          dataSource={jobs}
          renderItem={(job) => (
            <List.Item
              actions={[
                ...(job.state === "DUPLICATE" ? [<Button key="skip" onClick={() => void skip(job)}>跳过</Button>] : []),
                ...(job.state === "DONE" && job.documentId ? [
                  <Button key="read" type="primary" size="small" onClick={() => { setOpen(false); read(job.documentId!); }}>查看资料</Button>,
                ] : []),
                ...(["HASHING", "UPLOADING"].includes(job.state)
                  ? [
                      <Button
                        key="pause"
                        onClick={() => {
                          paused.current.add(job.key);
                          active.current?.controller.abort();
                        }}
                      >
                        暂停
                      </Button>,
                    ]
                  : []),
                ...(["FAILED", "PAUSED"].includes(job.state) && writable
                  ? [
                      <Button
                        key="resume"
                        onClick={() => {
                          paused.current.delete(job.key);
                          patch(job.key, { state: "QUEUED", error: undefined });
                        }}
                      >
                        继续上传
                      </Button>,
                    ]
                  : []),
                ...(["QUEUED", "FAILED", "PAUSED"].includes(job.state)
                  ? [
                      <Button key="cancel" onClick={() => void remove(job)}>
                        取消上传
                      </Button>,
                    ]
                  : []),
              ]}
            >
              <List.Item.Meta
                title={
                  <Space>
                    {job.file.name}
                    <Tag>{labels[job.state]}</Tag>
                  </Space>
                }
                description={
                  <>
                    {!["DUPLICATE", "SKIPPED"].includes(job.state) && <Progress
                      percent={job.progress}
                      size="small"
                      status={
                        job.state === "FAILED"
                          ? "exception"
                          : job.state === "DONE"
                            ? "success"
                            : "normal"
                      }
                    />}
                    {job.error && <span role="alert">{job.error}</span>}
                  </>
                }
              />
            </List.Item>
          )}
        />
      )}
      {!!resumable.length && (
        <List
          size="small"
          header="可恢复的上传"
          dataSource={resumable}
          renderItem={(session) => (
            <List.Item
              actions={[
                <Upload
                  key="resume"
                  accept={accept}
                  disabled={!writable}
                  showUploadList={false}
                  beforeUpload={(file) => {
                    choose(file, session);
                    return false;
                  }}
                >
                  <Button disabled={!writable}>选择原文件续传</Button>
                </Upload>,
                <Button
                  key="cancel"
                  onClick={() =>
                    void cancelSession(session.id).catch((failure) =>
                      message.error(failure.message),
                    )
                  }
                >
                  取消上传
                </Button>,
              ]}
            >
              <List.Item.Meta
                title={session.filename}
                description={`已上传${session.received.length}/${session.chunkCount}片 · 到期${new Date(session.expiresAt).toLocaleString("zh-CN")}`}
              />
            </List.Item>
          )}
        />
      )}
      </Drawer>
    </div>
  );
}
