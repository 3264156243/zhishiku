import { useEffect, useState } from "react";
import { Alert, App, Button, Empty, List, Space, Tag, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";

type Profile = { provider: string; model: string; dimensions: number };
type Job = { generationId: string; state: string; version: number; generationVersion: number;
  targetVersion: number; completedChunks: number; totalChunks: number; attempts: number; errorCode: string | null;
  appliedBuildId: string | null; profile?: Profile };
type Preview = { generationId: string; generationVersion: number; documentVersion: number; buildId: string | null; chunks: number; canApply: boolean; blockers: string[]; token: string };
type Configuration = { target: { version: number; model: string; dimensions: number; provider?: string };
  currentModel: string; currentDimensions: number; currentProvider?: string; writable: boolean;
  targetBuildApproved?: boolean; targetBuildAvailable?: boolean };
const labels: Record<string, string> = { QUEUED: "等待构建", RUNNING: "正在构建", RETRY_WAIT: "等待重试", SUCCEEDED: "候选已就绪", FAILED: "构建失败", BLOCKED: "需要重新确认", CANCELLED: "已取消" };
const activeStates = ["QUEUED", "RUNNING", "RETRY_WAIT"];

export default function EmbeddingTargetBuild({ documentId, library, documentVersion, buildId, active, onApplied }: {
  documentId: number; library: number; documentVersion: number; buildId: string | null; active: boolean; onApplied: () => Promise<void>;
}) {
  const { modal, message } = App.useApp();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();
  const [preview, setPreview] = useState<Preview>();
  useEffect(() => { setPreview(undefined); }, [active, documentVersion, buildId]);
  const path = `/admin/embedding-index/documents/${documentId}/target-jobs`;
  const config = useQuery({ queryKey: ["embedding-migration-target", library],
    queryFn: ({ signal }) => api<Configuration>(`/admin/embedding-index/libraries/${library}/migration-target`, { signal }), enabled: active, retry: false, refetchInterval: active ? 5000 : false });
  const records = useQuery({ queryKey: ["embedding-target-jobs", documentId], queryFn: ({ signal }) => api<Job[]>(path, { signal }),
    enabled: active, retry: false, refetchInterval: active ? 3000 : false });
  const current = config.isError ? undefined : config.data;
  useEffect(() => { if (records.isError || config.isError) setPreview(undefined); }, [records.isError, config.isError]);
  useEffect(() => { setPreview(undefined); }, [current?.target.version]);
  const rows = records.isError ? [] : records.data ?? [];
  const sameTarget = current != null && current.target.version > 0
    && current.target.model === current.currentModel && current.target.dimensions === current.currentDimensions
    && current.target.provider === current.currentProvider;
  const available = current?.targetBuildAvailable ?? sameTarget;
  const blocked = busy || records.isError || config.isError || !current?.writable;
  const checked = active && !records.isError && !config.isError && rows.some(job => job.generationId === preview?.generationId && job.generationVersion === preview?.generationVersion) ? preview : undefined;
  async function inspect(job: Job) {
    if (blocked) return;
    setBusy(true); setPreview(undefined); setError(undefined);
    try { setPreview(await api<Preview>(`${path}/${job.generationId}/switch-preview`, json("POST", {}))); }
    catch (failure) { setError(failure instanceof Error ? failure.message : "无法核对候选，请重新载入"); }
    finally { setBusy(false); }
  }
  function apply() {
    if (blocked || !checked?.canApply) return;
    const value = checked;
    modal.confirm({ title: "将候选切换为当前索引？", okText: "确认切换", cancelText: "返回",
      content: `将完整替换此资料的 ${value.chunks} 段索引，不更改原文件、正文或权限。需要保留旧向量时，请先保存当前索引快照。`,
      async onOk() {
        setBusy(true); setError(undefined); setPreview(undefined);
        try {
          await api(`${path}/${value.generationId}/apply`, json("POST", { generationVersion: value.generationVersion, documentVersion: value.documentVersion, buildId: value.buildId, token: value.token }));
          message.success("候选已切换为当前索引"); await onApplied();
        } catch (failure) { setError(failure instanceof Error ? failure.message : "切换失败，请重新核对"); }
        finally { await records.refetch(); setBusy(false); }
      },
    });
  }
  function perform(action: "submit" | "cancel" | "retry" | "delete", job?: Job) {
    if (blocked) return;
    const titles = { submit: "构建目标索引？", cancel: "取消目标构建？", retry: "重试目标构建？", delete: "清理目标候选？" };
    modal.confirm({ title: titles[action], okText: action === "delete" ? "清理候选" : action === "cancel" ? "取消构建" : "确认构建", cancelText: "返回",
      okButtonProps: { danger: action === "delete" },
      content: action === "delete" ? "将永久清理此候选及其向量。冻结资料禁止清理。" : action === "cancel" ? "已发出的模型请求可能继续执行，其结果不会再写入候选。已完成片段保留，可重试或清理。" :
        `资料正文片段将发送至已批准的 ${current?.target.model ?? ""}，在后台独立构建候选。当前索引继续提供检索。`,
      async onOk() {
        setBusy(true); setError(undefined); setPreview(undefined);
        try {
          if (action === "submit") await api(path, json("POST", { documentVersion, targetVersion: current!.target.version }));
          else if (action === "delete") await api(`${path}/${job!.generationId}`, json("DELETE", { version: job!.generationVersion }));
          else await api(`${path}/${job!.generationId}/${action}`, json("POST", { version: job!.version }));
          message.success(action === "submit" ? "目标构建已排队，可关闭面板" : "操作已完成");
        } catch (failure) { setError(failure instanceof Error ? failure.message : "操作失败，请重新载入"); }
        finally { await records.refetch(); setBusy(false); }
      },
    });
  }
  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    <Typography.Text type="secondary">{current && current.target.version > 0 && !sameTarget
      ? "为新模型构建独立候选。候选就绪后可查看或清理，检索继续使用当前索引。"
      : "独立构建目标候选。候选就绪后可核对并确认切换，当前索引在切换前继续提供检索。"}</Typography.Text>
    {config.isError || records.isError ? <Alert type="error" message="无法读取目标构建，已隐藏旧记录" action={<Button onClick={() => { void config.refetch(); void records.refetch(); }}>重新载入</Button>} /> : <>
      {!available && <Alert type="info" message={current?.target.version === 0 ? "请先在模型迁移准备中保存目标配置"
        : current?.targetBuildApproved ? "请先在模型迁移准备中核验当前目标接口"
        : "此知识库尚未获批使用当前目标构建候选"} />}
      {available && !sameTarget && <Alert type="info" message="可构建独立候选，当前模型继续提供检索" />}
      <Button type="primary" loading={busy} disabled={blocked || !available || rows.some(job => activeStates.includes(job.state)) || records.isPending}
        onClick={() => perform("submit")}>构建目标索引</Button>
      {error && <Alert type="error" message={error} />}
      {checked && <Space role="region" aria-label="候选切换核对" direction="vertical" style={{ width: "100%" }}>
        <Alert type={checked.canApply ? "info" : "warning"} showIcon message={checked.canApply ? `候选核对通过，完整覆盖此资料 ${checked.chunks} 段` : "当前不能切换候选"}
          description={checked.canApply ? "已核对模型、正文、原文位置、向量封存及当前索引版本。核对不会修改索引。" : checked.blockers.join("；")} />
        <Space wrap>{checked.canApply && <Button type="primary" disabled={blocked} onClick={apply}>确认切换候选</Button>}
          <Button disabled={busy} onClick={() => setPreview(undefined)}>收起核对结果</Button></Space>
      </Space>}
      <List loading={records.isPending} dataSource={rows} locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="尚无目标构建" /> }}
        renderItem={job => {
          const sameProfile = job.profile == null || (job.profile.provider === current?.currentProvider &&
            job.profile.model === current?.currentModel && job.profile.dimensions === current?.currentDimensions);
          const currentTarget = job.targetVersion === current?.target.version;
          return <List.Item key={job.generationId}><Space direction="vertical" size="small" style={{ width: "100%", overflowWrap: "anywhere" }}>
          <Space wrap><Tag color={job.state === "SUCCEEDED" ? "green" : ["FAILED", "BLOCKED"].includes(job.state) ? "orange" : "default"}>{job.appliedBuildId ? "候选已应用" : labels[job.state] ?? job.state}</Tag><span>目标 V{job.targetVersion} · 已存储 {job.completedChunks}/{job.totalChunks} 段</span></Space>
          {job.profile && <Typography.Text type="secondary">{job.profile.model} · {job.profile.dimensions} 维</Typography.Text>}
          {job.errorCode && <Typography.Text type="secondary">{job.errorCode === "MODEL_UNAVAILABLE" ? "模型暂不可用，已完成片段保留。最多连续尝试3次。" : job.errorCode === "RETRY_EXHAUSTED" ? "任务多次中断，请检查后台服务后重试。已完成片段保留。" : "当前资料、授权或配置已变化，请重新核对。"}</Typography.Text>}
          <Space wrap>{activeStates.includes(job.state) ? <Button size="small" disabled={blocked} onClick={() => perform("cancel", job)}>取消构建</Button> : <>
            {job.state === "SUCCEEDED" && !job.appliedBuildId && currentTarget && sameProfile && <Button size="small" disabled={blocked} onClick={() => void inspect(job)}>切换前核对</Button>}
            {["FAILED", "BLOCKED", "CANCELLED"].includes(job.state) && <Button size="small" disabled={blocked || !available || !currentTarget} onClick={() => perform("retry", job)}>重试构建</Button>}
            <Button size="small" danger disabled={blocked} onClick={() => perform("delete", job)}>清理候选</Button>
          </>}</Space>
        </Space></List.Item>;
        }} />
    </>}
  </Space>;
}
