import { useState } from "react";
import { Alert, App, Button, Collapse, Drawer, Empty, List, Progress, Select, Space, Switch, Tag, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { RightOutlined } from "@ant-design/icons";
import { api, json, type Document } from "../api";
import EmbeddingPublications, { type IndexPublication } from "./EmbeddingPublications";
import EmbeddingSnapshots from "./EmbeddingSnapshots";
import EmbeddingMigration from "./EmbeddingMigration";
import EmbeddingTargetBuild from "./EmbeddingTargetBuild";
import EmbeddingLibrarySwitch from "./EmbeddingLibrarySwitch";
import EmbeddingLibrarySnapshots from "./EmbeddingLibrarySnapshots";

type Status = {
  model: string;
  configured: boolean;
  librarySnapshotsAvailable?: boolean;
  testLibraries: { id: number; name: string }[];
  chunking?: { algorithm: string; maxCodePoints: number; minimumBoundaryCodePoints: number };
};
type Policy = { enabled: boolean; version: number };
type Job = {
  documentId: number; title: string; runId: string; source: string; state: string;
  version: number; attempts: number; maxAttempts: number; nextAttemptAt: string;
  updatedAt: string; resultChunks: number; totalChunks: number; completedChunks: number; errorCode: string | null;
};
const jobLabels: Record<string, string> = {
  QUEUED: "等待处理", RUNNING: "正在建立索引", RETRY_WAIT: "等待自动重试", PAUSED: "知识库归档，已暂停",
  SUCCEEDED: "已完成", FAILED: "重试已用尽", BLOCKED: "需重新确认资料", CANCELLED: "已取消",
};
const activeStates = ["QUEUED", "RUNNING", "RETRY_WAIT", "PAUSED"];
const reasonLabels: Record<string, string> = {
  MODEL_UNAVAILABLE: "模型暂不可用，已完成批次暂存，原索引保留",
  SOURCE_UNAVAILABLE: "资料、权限或配置已变化，请重新确认后重试",
  LEASE_EXHAUSTED: "任务多次中断，请检查服务后重试",
  POLICY_CHANGED: "自动更新设置已变化",
};
type DocumentIndex = {
  documentVersion: number;
  contentRevision: number;
  indexedRevision: number | null;
  buildId: string | null;
  indexedChunks: number;
  state: "MISSING" | "STALE" | "READY" | "INACTIVE";
  eligible: boolean;
  publication: IndexPublication | null;
  chunkingMatchesCurrent: boolean | null;
};
const indexLabels = {
  MISSING: "未建立索引",
  STALE: "需重建索引",
  READY: "索引已就绪",
  INACTIVE: "索引暂停使用",
};
const path = "/admin/embedding-index";

export default function EmbeddingIndex({ label = "向量检索试用" }: { label?: string }) {
  const { message, modal } = App.useApp();
  const [open, setOpen] = useState(false);
  const [libraryChoice, selectLibrary] = useState<number>();
  const [document, selectDocument] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [expanded, setExpanded] = useState<string[]>([]);
  const status = useQuery({
    queryKey: ["embedding-index"],
    queryFn: ({ signal }) => api<Status>(path, { signal }),
    enabled: open,
    retry: false,
    refetchInterval: open ? 5000 : false,
  });
  const libraries = status.isError ? [] : status.data?.testLibraries ?? [];
  const library = libraries.length === 1
    ? libraries[0].id
    : libraries.find(item => item.id === libraryChoice)?.id;
  const documents = useQuery({
    queryKey: ["embedding-index-documents", library],
    queryFn: ({ signal }) => api<Document[]>(`/libraries/${library}/documents`, { signal }),
    enabled: open && library != null,
    retry: false,
    refetchInterval: open ? 5000 : false,
  });
  const options = documents.isError || status.isError ? [] : (documents.data ?? [])
    .map(item => ({ label: item.title, value: item.id }));
  const selected = options.find(item => item.value === document);
  const details = useQuery({
    queryKey: ["embedding-index-details", library, selected?.value],
    queryFn: ({ signal }) => api<DocumentIndex>(`${path}/documents/${selected?.value}`, { signal }),
    enabled: open && library != null && selected !== undefined,
    retry: false,
    refetchInterval: open ? 3000 : false,
  });
  const policy = useQuery({
    queryKey: ["embedding-policy", library],
    queryFn: ({ signal }) => api<Policy>(`${path}/libraries/${library}/policy`, { signal }),
    enabled: open && library != null, retry: false, refetchInterval: open ? 5000 : false,
  });
  const jobs = useQuery({
    queryKey: ["embedding-jobs", library],
    queryFn: ({ signal }) => api<Job[]>(`${path}/libraries/${library}/jobs`, { signal }),
    enabled: open && library != null, retry: false, refetchInterval: open ? 3000 : false,
  });
  const taskItems = jobs.isError || status.isError ? [] : jobs.data ?? [];
  const selectedTask = taskItems.find(item => item.documentId === document);
  const pending = selectedTask != null && activeStates.includes(selectedTask.state);
  const current = details.isError ? undefined : details.data;
  const canAct = selected !== undefined && current !== undefined && !details.isFetching && !busy;

  async function refresh() {
    await Promise.allSettled([...(selected ? [details.refetch()] : []), jobs.refetch(), policy.refetch()]);
  }

  function changePolicy(enabled: boolean) {
    const snapshot = policy.isError ? undefined : policy.data;
    if (!snapshot || busy || library == null) return;
    modal.confirm({
      title: enabled ? "启用此库的自动索引更新？" : "关闭自动索引更新？",
      content: enabled
        ? "此后新发布、修订发布或恢复的合规资料会自动发送正文片段至硅基流动。现有资料不会批量补建；受限资料逐项校验授权。"
        : "未完成的自动任务会取消。已建立的索引及手动任务保留。",
      okText: enabled ? "确认启用" : "关闭自动更新", cancelText: "取消",
      async onOk() {
        setBusy(true);
        try {
          await api(`${path}/libraries/${library}/policy`, json("PUT", { enabled, version: snapshot.version }));
          message.success(enabled ? "自动更新已启用" : "自动更新已关闭");
        } catch (error) { message.error(error instanceof Error ? error.message : "设置失败"); }
        finally { await refresh(); setBusy(false); }
      },
    });
  }

  function changeTask(task: Job, retry: boolean) {
    modal.confirm({
      title: retry ? "重新建立此资料的索引？" : "取消此索引任务？",
      content: retry ? "将重新校验当前资料和权限，并发送当前正文片段至硅基流动。" : "已发出的模型请求可能继续执行，其返回结果不会再写入索引。",
      okText: retry ? "重试" : "取消任务", cancelText: "返回",
      async onOk() {
        setBusy(true);
        try {
          await api(`${path}/documents/${task.documentId}/jobs/${retry ? "retry" : "cancel"}`, json("POST", { version: task.version }));
          message.success(retry ? "任务已重新排队" : "任务已取消");
        } catch (error) { message.error(error instanceof Error ? error.message : "操作失败"); }
        finally { await refresh(); setBusy(false); }
      },
    });
  }

  function changeIndex(remove: boolean) {
    if (!canAct || (remove ? current.buildId == null : !current.eligible)) return;
    const title = remove ? "移除向量索引" : current.buildId ? "重建索引" : "建立索引";
    modal.confirm({
      title: `${title}？`,
      content: remove
        ? `「${selected.label}」将退出语义检索，未完成的索引任务会取消。`
        : `「${selected.label}」的正文片段将发送至硅基流动。`,
      okText: title,
      cancelText: "取消",
      okButtonProps: { danger: remove },
      async onOk() {
        setBusy(true);
        try {
          await api(`${path}/documents/${selected.value}${remove ? "" : "/jobs"}`, json(remove ? "DELETE" : "POST", {
            documentVersion: current.documentVersion,
            buildId: current.buildId,
          }));
          message.success(remove ? "向量索引已移除" : "索引任务已提交，可关闭面板继续工作");
        } catch (error) {
          message.error(error instanceof Error ? error.message : "索引操作失败");
        } finally {
          await refresh();
          setBusy(false);
        }
      },
    });
  }

  return (
    <>
      <Button onClick={() => { selectLibrary(undefined); selectDocument(undefined); setExpanded([]); setOpen(true); }}>{label}</Button>
      <Drawer title="向量检索试用" open={open} width="min(640px, 100vw)" onClose={() => setOpen(false)} loading={status.isPending}>
        {status.isError ? (
          <Alert type="error" message="无法读取向量检索配置" action={<Button onClick={() => void status.refetch()}>重试</Button>} />
        ) : libraries.length === 0 ? (
          <Alert type="info" message={status.data?.configured ? "当前账号没有可访问的试用库" : "尚未启用试用知识库"} />
        ) : (
          <Space direction="vertical" size="middle" style={{ width: "100%" }}>
            <Alert type="info" showIcon message={status.data?.model}
              description="问答仅在查询范围全部属于试用库时调用硅基流动。建立索引会发送所选资料的正文片段。" />
            {libraries.length > 1 && <Select value={library} aria-label="选择试用知识库" placeholder="选择试用知识库"
              style={{ width: "100%" }} disabled={busy}
              options={libraries.map(item => ({ value: item.id, label: item.name }))}
              onChange={value => { selectLibrary(value); selectDocument(undefined); setExpanded([]); }} />}
            {documents.isError && <Alert type="error" message="无法读取测试库资料，请检查当前账号是否有测试库访问权限。" action={<Button onClick={() => void documents.refetch()}>重试</Button>} />}
            {library != null && <Select value={selected?.value} onChange={value => { selectDocument(value); setExpanded([]); }} options={options}
              style={{ width: "100%" }} placeholder="选择测试资料"
              aria-label="选择测试资料" showSearch optionFilterProp="label"
              loading={documents.isFetching} disabled={documents.isError || busy} />}
            {selected && details.isFetching && <span role="status">正在读取索引状态</span>}
            {selected && details.isError && <Alert type="error" message="无法读取索引状态" action={<Button onClick={() => void details.refetch()}>重试</Button>} />}
            {selected && current && (
              <>
                <Space wrap>
                  <Tag color={current.state === "READY" ? "green" : current.state === "STALE" ? "orange" : "default"}>{indexLabels[current.state]}</Tag>
                  <span>当前正文 V{current.contentRevision}</span>
                  {current.indexedRevision !== null && <span>索引正文 V{current.indexedRevision} · {current.indexedChunks} 段</span>}
                </Space>
                {!current.eligible && <p>只有当前有效、已发布且解析完成的合规试用资料可以建立索引。</p>}
                <Space wrap>
                  <Button type="primary" onClick={() => changeIndex(false)} disabled={!canAct || !current.eligible || pending}>
                    {pending ? "任务处理中" : current.buildId ? "重建索引" : "建立索引"}
                  </Button>
                  {current.buildId && <Button danger onClick={() => changeIndex(true)} disabled={!canAct}>移除向量索引</Button>}
                  <Button onClick={() => void refresh()} disabled={busy}>刷新状态</Button>
                </Space>
              </>
            )}
            {library != null && <>
              <Typography.Title level={5} style={{ margin: 0 }}>索引任务</Typography.Title>
              <Typography.Text type="secondary">当前可读资料的最近100项任务，每3秒更新。重复提交会复用正在处理的任务。</Typography.Text>
              {jobs.isError ? <Alert type="error" message="无法读取索引任务，已隐藏旧记录" action={<Button onClick={() => void jobs.refetch()}>重试</Button>} /> :
                <List loading={jobs.isPending} dataSource={taskItems} pagination={{ pageSize: 5, hideOnSinglePage: true, size: "small" }} locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="尚无索引任务" /> }}
                  renderItem={task => <List.Item actions={[
                    activeStates.includes(task.state)
                      ? <Button key="cancel" size="small" disabled={busy} onClick={() => changeTask(task, false)}>取消任务</Button>
                      : ["FAILED", "BLOCKED", "CANCELLED"].includes(task.state)
                        ? <Button key="retry" size="small" disabled={busy} onClick={() => changeTask(task, true)}>重试</Button> : null,
                  ]}>
                    <List.Item.Meta title={<Typography.Text ellipsis={{ tooltip: task.title }} style={{ maxWidth: "min(280px, 45vw)" }}>{task.title}</Typography.Text>}
                      description={<Space direction="vertical" size={2}>
                        <Space wrap><Tag color={task.state === "SUCCEEDED" ? "green" : task.state === "FAILED" || task.state === "BLOCKED" ? "orange" : "default"}>{jobLabels[task.state] ?? task.state}</Tag>
                          <span>{task.source === "AUTO" ? "自动更新" : "手动提交"} · 尝试 {task.attempts}/{task.maxAttempts}{task.state === "SUCCEEDED" ? ` · ${task.resultChunks}段` : ""}</span></Space>
                        {task.totalChunks > 0 && <div style={{ width: "min(260px, 48vw)" }}>
                          <Progress percent={Math.floor(task.completedChunks / task.totalChunks * 100)} size="small" showInfo={false}
                            status={task.state === "SUCCEEDED" ? "success" : "normal"} />
                          <span>{task.state === "SUCCEEDED" ? "已发布" : "已暂存"} {task.completedChunks}/{task.totalChunks} 段
                            {task.state !== "SUCCEEDED" && task.completedChunks === task.totalChunks ? "，等待整份发布" : ""}</span>
                        </div>}
                        {task.errorCode && <Typography.Text type="secondary">{reasonLabels[task.errorCode] ?? "任务暂不可用，请重新确认后重试"}</Typography.Text>}
                        {task.state === "RETRY_WAIT" && <span>下次重试：{new Date(task.nextAttemptAt).toLocaleTimeString()}</span>}
                      </Space>} />
                  </List.Item>} />}
              <Collapse key={`embedding-options-${library}`} ghost activeKey={expanded} expandIcon={({ isActive }) => <RightOutlined rotate={isActive ? 90 : 0} aria-hidden />}
                onChange={keys => setExpanded(Array.isArray(keys) ? keys : [keys])} items={[
                { key: "migration", label: "模型迁移准备", children:
                  <EmbeddingMigration key={library} library={library} active={open && expanded.includes("migration")} /> },
                { key: "library-switch", label: "整库索引切换", children:
                  <EmbeddingLibrarySwitch key={library} library={library} active={open && expanded.includes("library-switch")} onApplied={refresh}
                    librarySnapshotsAvailable={status.data?.librarySnapshotsAvailable === true} /> },
                ...(status.data?.librarySnapshotsAvailable ? [{ key: "library-snapshots", label: "整库快照与恢复", children:
                  <EmbeddingLibrarySnapshots key={library} library={library} active={open && expanded.includes("library-snapshots")} refresh={refresh} /> }] : []),
                ...(selected && current ? [{ key: "publications", label: "索引发布记录", children:
                  <EmbeddingPublications key={selected.value} documentId={selected.value} active={open && expanded.includes("publications")}
                    buildId={current.buildId} publication={current.publication} matchesCurrent={current.chunkingMatchesCurrent} />,
                }] : []),
                ...(selected && current ? [{ key: "target-build", label: "目标索引构建", children:
                  <EmbeddingTargetBuild key={selected.value} documentId={selected.value} library={library}
                    documentVersion={current.documentVersion} buildId={current.buildId} onApplied={refresh} active={open && expanded.includes("target-build")} />,
                }] : []),
                ...(selected && current ? [{ key: "snapshots", label: "索引快照与恢复", children:
                  <EmbeddingSnapshots key={`${selected.value}:${current.documentVersion}:${current.buildId}`} documentId={selected.value}
                    active={open && expanded.includes("snapshots")} documentVersion={current.documentVersion} buildId={current.buildId}
                    canCreate={current.state === "READY" && current.publication != null} disabled={!canAct} refresh={refresh} />,
                }] : []),
                { key: "chunking", label: "当前切分策略", children: <Space direction="vertical">
                  <Typography.Text>按标题、段落、句子和表格单元格边界切分，保留原文位置。</Typography.Text>
                  {status.data?.chunking && <Typography.Text type="secondary">
                    新任务每段最多 {status.data.chunking.maxCodePoints} 个字符（按 Unicode 码点计算）。
                    上限内的单元格优先保持完整，超长单元格仍需拆分。
                    策略版本：{status.data.chunking.algorithm}
                  </Typography.Text>}
                  <Typography.Text type="secondary">调整部署配置后，手动重建才能应用到既有索引。原索引在新任务完整发布前保留。</Typography.Text>
                </Space> },
                { key: "auto", label: "自动更新设置", children:
                policy.isError ? <Alert type="error" message="无法读取自动更新设置" action={<Button onClick={() => void policy.refetch()}>重试</Button>} /> : <Space direction="vertical">
                  <Space><span>此库发布后自动建立索引</span><Switch checked={policy.data?.enabled ?? false} disabled={busy || !policy.data || policy.isFetching} onChange={changePolicy} aria-label="此库发布后自动建立索引" /></Space>
                  <Typography.Text type="secondary">默认关闭，仅库管理者可启用。正文片段会发送至硅基流动；不补建历史资料，单资料最多512段，每批最多32段、每库最多1024段。关闭会取消未完成的自动任务。</Typography.Text>
                </Space>,
              }]} />
            </>}
          </Space>
        )}
      </Drawer>
    </>
  );
}
