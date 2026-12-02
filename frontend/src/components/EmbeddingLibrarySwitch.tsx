import { useEffect, useState } from "react";
import { Alert, App, Button, Empty, List, Space, Tag, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";
import EmbeddingBatchHistory from "./EmbeddingBatchHistory";

type Configuration = { target: { version: number }; writable: boolean };
type Item = { documentId: number; title: string; currentChunks: number; targetChunks: number; action: string; reason: string };
type Preview = { targetVersion: number; eligible: number; ready: number; excluded: number; targetChunks: number;
  canApply: boolean; blockers: string[]; items: Item[]; token: string };
type BuildPreview = { targetVersion: number; documents: number; chunks: number; canSubmit: boolean; blockers: string[]; token: string };
const labels: Record<string, string> = { READY: "可切换", MISSING: "缺少候选", AMBIGUOUS: "候选重复", BLOCKED: "需处理", EXCLUDED: "不参与" };

export default function EmbeddingLibrarySwitch({ library, active, onApplied, librarySnapshotsAvailable }: {
  library: number; active: boolean; onApplied: () => Promise<void>; librarySnapshotsAvailable: boolean;
}) {
  const { modal, message } = App.useApp();
  const [requested, setRequested] = useState(false);
  const [buildRequested, setBuildRequested] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();
  const prefix = `/admin/embedding-index/libraries/${library}`;
  const config = useQuery({ queryKey: ["embedding-migration-target", library],
    queryFn: ({ signal }) => api<Configuration>(`${prefix}/migration-target`, { signal }), enabled: active, retry: false, refetchInterval: active ? 5000 : false });
  const targetVersion = config.isError ? undefined : config.data?.target.version;
  useEffect(() => { setRequested(false); setBuildRequested(false); setError(undefined); }, [active, targetVersion]);
  const preview = useQuery({ queryKey: ["embedding-library-switch", library, targetVersion],
    queryFn: ({ signal }) => api<Preview>(`${prefix}/candidate-switch/preview`, { ...json("POST", { targetVersion }), signal }),
    enabled: active && requested && !busy && !config.isError && (targetVersion ?? 0) > 0,
    retry: false, refetchInterval: active && requested && !busy ? 5000 : false });
  const report = active && requested && !config.isError && !preview.isError ? preview.data : undefined;
  const build = useQuery({ queryKey: ["embedding-library-build", library, targetVersion],
    queryFn: ({ signal }) => api<BuildPreview>(`${prefix}/candidate-switch/build-preview`, { ...json("POST", { targetVersion }), signal }),
    enabled: active && buildRequested && !busy && !config.isError && (targetVersion ?? 0) > 0,
    retry: false, refetchInterval: active && buildRequested && !busy ? 5000 : false });
  const buildReport = active && buildRequested && !config.isError && !build.isError ? build.data : undefined;
  function submitBuild() {
    if (!buildReport?.canSubmit || busy || build.isFetching || !config.data?.writable) return;
    const checked = buildReport;
    modal.confirm({ title: "批量构建缺少的候选索引？", okText: "确认批量构建", cancelText: "返回",
      content: `${checked.documents} 份资料的 ${checked.chunks} 段正文将由后台发送给已批准的硅基流动模型。已有就绪候选保留，当前索引继续服务。构建完成后可再核对并切换。`,
      async onOk() {
        setBusy(true); setError(undefined); setBuildRequested(false);
        try {
          const result = await api<{ documents: number }>(`${prefix}/candidate-switch/build`,
            json("POST", { targetVersion: checked.targetVersion, token: checked.token }));
          message.success(`已为 ${result.documents} 份资料排队构建候选`);
          setRequested(true);
          await preview.refetch();
        } catch (failure) { setError(failure instanceof Error ? failure.message : "提交失败，请重新核对构建条件"); }
        finally { setBusy(false); }
      },
    });
  }
  function apply() {
    if (!report?.canApply || busy || !config.data?.writable) return;
    const checked = report;
    const backup = librarySnapshotsAvailable ? "在「整库快照与恢复」保存快照" : "逐份保存索引快照";
    modal.confirm({ title: "切换此知识库的全部候选索引？", okText: "确认整库切换", cancelText: "返回",
      content: `将一次替换 ${checked.eligible} 份资料的 ${checked.targetChunks} 段索引。若需保留旧索引，请先${backup}。中途失败会回滚全部切换。`,
      async onOk() {
        setBusy(true); setError(undefined); setRequested(false);
        try {
          await api(`${prefix}/candidate-switch/apply`, json("POST", { targetVersion: checked.targetVersion, token: checked.token }));
          message.success(`已完成 ${checked.eligible} 份资料的整库索引切换`); await onApplied();
        } catch (failure) { setError(failure instanceof Error ? failure.message : "切换失败，请重新核对整库覆盖"); }
        finally { setBusy(false); }
      },
    });
  }
  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    <Typography.Text type="secondary">核对全部资料的权限和候选覆盖，再一次确认切换。每份参与检索的资料需保留一份当前目标的就绪候选，当前仅支持同模型切换。</Typography.Text>
    {config.isError ? <Alert type="error" message="无法读取整库切换配置，已隐藏旧清单" action={<Button onClick={() => void config.refetch()}>重新载入</Button>} /> : <>
      {(targetVersion ?? 0) === 0 && <Typography.Text type="secondary">请先在模型迁移准备中保存目标配置。</Typography.Text>}
      <Space wrap>
        <Button loading={buildRequested && build.isFetching} disabled={busy || (targetVersion ?? 0) === 0 || config.isPending}
          onClick={() => { setBuildRequested(true); setError(undefined); void build.refetch(); }}>核对批量构建</Button>
        <Button type={report?.canApply ? "default" : "primary"} aria-label="核对整库覆盖" loading={requested && preview.isFetching}
          disabled={busy || (targetVersion ?? 0) === 0 || config.isPending} onClick={() => { setRequested(true); setError(undefined); if (requested) void preview.refetch(); }}>核对整库覆盖</Button>
      </Space>
      {error && <Alert type="error" message={error} />}
      {buildRequested && build.isError && <Alert type="error" showIcon message="无法核对批量构建条件"
        action={<Button onClick={() => void build.refetch()}>重新核对构建</Button>} />}
      {buildReport && <Space role="region" aria-label="整库批量构建预检" direction="vertical" style={{ width: "100%" }}>
        <Alert type={buildReport.canSubmit ? "info" : "warning"} showIcon
          message={buildReport.canSubmit ? `可构建 ${buildReport.documents} 份资料，共 ${buildReport.chunks} 段` : "当前不能批量构建"}
          description={buildReport.canSubmit ? "确认后将把缺少候选的资料加入后台队列。" : buildReport.blockers.join("；")} />
        {buildReport.canSubmit && <Button type="primary" disabled={busy || build.isFetching} onClick={submitBuild}>提交批量构建</Button>}
      </Space>}
      {requested && preview.isError && <Alert type="error" showIcon message="无法核对整库覆盖，已隐藏旧清单"
        description={preview.error instanceof Error ? preview.error.message : "请检查权限、候选及资料状态后重试。"}
        action={<Button onClick={() => void preview.refetch()}>重新核对</Button>} />}
      {report && <Space role="region" aria-label="整库候选覆盖清单" direction="vertical" size="middle" style={{ width: "100%" }}>
        <Alert type={report.canApply ? "info" : "warning"} showIcon message={report.canApply ? "整库候选覆盖核对通过" : "整库候选尚未满足切换条件"}
          description={report.canApply ? "确认后将以同一事务切换全部参与资料的候选。核对不会修改当前索引。" : report.blockers.join("；")} />
        <Typography.Text>参与 {report.eligible} 份 · 可切换 {report.ready} 份 · 不参与 {report.excluded} 份</Typography.Text>
        <Typography.Text type="secondary">目标 V{report.targetVersion} · 目标片段{report.items.some(item => item.targetChunks > 512) ? "至少" : "预计"} {report.targetChunks} 段；未参与资料的索引保留。</Typography.Text>
        {report.canApply && <Button type="primary" disabled={busy || preview.isFetching || !config.data?.writable} onClick={apply}>切换整库索引</Button>}
        <List dataSource={report.items} pagination={{ pageSize: 5, hideOnSinglePage: true, size: "small" }} locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无资料" /> }}
          renderItem={item => <List.Item key={item.documentId}><Space direction="vertical" size={2} style={{ width: "100%", overflowWrap: "anywhere" }}>
            <Space wrap><Tag color={item.action === "READY" ? "green" : item.action === "EXCLUDED" ? "default" : "orange"}>{labels[item.action]}</Tag><span>{item.title}</span></Space>
            <Typography.Text type="secondary">{item.reason} · 当前 {item.currentChunks} 段／目标{item.targetChunks > 512 ? "至少" : ""} {item.targetChunks} 段</Typography.Text>
          </Space></List.Item>} />
      </Space>}
      <EmbeddingBatchHistory path={`${prefix}/candidate-switch/batches`} active={active} />
    </>}
  </Space>;
}
