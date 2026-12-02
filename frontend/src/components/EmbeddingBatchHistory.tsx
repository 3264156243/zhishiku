import { useState } from "react";
import { Alert, App, Button, Collapse, Empty, List, Space, Typography } from "antd";
import { RightOutlined } from "@ant-design/icons";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";

type Batch = {
  id: number; targetVersion: number; createdAt: string; documents: number; chunks: number;
  completedChunks: number; pending: number; ready: number; applied: number; failed: number;
  blocked: number; cancelled: number; removed: number; retryToken: string | null;
};
type Page = { items: Batch[]; nextBefore: number | null };

function counts(batch: Batch) {
  return [
    [batch.pending, "处理中"], [batch.ready, "候选就绪"], [batch.applied, "已应用"],
    [batch.failed, "失败"], [batch.blocked, "待核对"], [batch.cancelled, "已取消"],
    [batch.removed, "记录已清理"],
  ].filter(([value]) => Number(value) > 0).map(([value, label]) => `${label} ${value} 份`).join(" · ");
}

function History({ path }: { path: string }) {
  const { message, modal } = App.useApp();
  const [cursors, setCursors] = useState<number[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string>();
  const before = cursors.at(-1);
  const history = useQuery({
    queryKey: ["embedding-batch-history", path, before],
    queryFn: ({ signal }) => api<Page>(path + (before ? `?before=${before}` : ""), { signal }),
    retry: false,
    refetchInterval: 5000,
  });
  const report = history.isError ? undefined : history.data;
  const next = report?.nextBefore;

  function retry(batch: Batch) {
    if (!batch.retryToken || busy) return;
    modal.confirm({
      title: `重试批次 #${batch.id} 的失败任务？`,
      okText: "确认重试",
      cancelText: "返回",
      content: `后台将继续处理 ${batch.failed} 份失败资料，构建时会将正文片段发送给已批准的模型。`,
      async onOk() {
        setBusy(true); setError(undefined);
        try {
          const result = await api<{ jobs: number }>(`${path}/${batch.id}/retry`, json("POST", { token: batch.retryToken }));
          message.success(`已重新排队 ${result.jobs} 份失败资料`);
        } catch (failure) {
          setError(failure instanceof Error ? failure.message : "重试失败，请重新载入");
        } finally {
          await history.refetch(); setBusy(false);
        }
      },
    });
  }

  return <Space direction="vertical" style={{ width: "100%" }}>
    {history.isError && <Alert type="error" showIcon message="无法读取批次历史，已隐藏旧记录"
      action={<Button onClick={() => void history.refetch()}>重新载入</Button>} />}
    {error && <Alert type="error" showIcon message={error} />}
    {!history.isError && <List loading={history.isPending} dataSource={report?.items ?? []}
      locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无批次" /> }}
      renderItem={batch => <List.Item key={batch.id}>
        <Space direction="vertical" style={{ width: "100%" }}>
          <Typography.Text strong>批次 #{batch.id} · 目标 V{batch.targetVersion}</Typography.Text>
          <Typography.Text type="secondary">{new Date(batch.createdAt).toLocaleString("zh-CN")} · 共 {batch.documents} 份</Typography.Text>
          <Typography.Text>{counts(batch)}</Typography.Text>
          <Typography.Text type="secondary">当前保留 {batch.completedChunks}/{batch.chunks} 段</Typography.Text>
          {batch.retryToken && <Button size="small" disabled={busy} onClick={() => retry(batch)}>重试失败任务</Button>}
        </Space>
      </List.Item>} />}
    <Space wrap>
      {before && <Button size="small" onClick={() => { setError(undefined); setCursors(cursors.slice(0, -1)); }}>较新批次</Button>}
      {next && <Button size="small" onClick={() => { setError(undefined); setCursors([...cursors, next]); }}>更早批次</Button>}
    </Space>
  </Space>;
}

export default function EmbeddingBatchHistory({ path, active }: { path: string; active: boolean }) {
  const [expanded, setExpanded] = useState(false);
  return <Collapse size="small" activeKey={active && expanded ? ["history"] : []}
    expandIcon={({ isActive }) => <RightOutlined rotate={isActive ? 90 : 0} aria-hidden />}
    onChange={keys => setExpanded(keys.includes("history"))}
    items={[{ key: "history", label: "批次历史", children: active && expanded && <History path={path} /> }]} />;
}
