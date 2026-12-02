import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Button, Card, List, Space, Spin, Tag, Typography } from "antd";
import { api, type Library } from "../api";

type Batch = {
  cursor: number;
  created: number;
  revised: number;
  deleted: number;
  skipped: number;
  completedAt: string;
  replay: boolean;
};

type ConnectorStatus = {
  configured: boolean;
  active: boolean;
  sourceId: string | null;
  libraryId: number | null;
  lastBatch: Batch | null;
};

const failureText = {
  SOURCE_INVALID: "源清单或文件校验失败，请核对导出批次。",
  SOURCE_UNAVAILABLE: "无法读取源目录、清单或文件，请检查数据源可用性。",
  BATCH_REJECTED: "批次未能提交，请核对游标和目标库的资料状态。",
  SERVICE_ERROR: "服务未能提交批次，请联系部署人员检查服务状态。",
};

const outcomeTags = {
  SUCCEEDED: { label: "已提交", color: "success" },
  REPLAYED: { label: "已重放", color: "default" },
  FAILED: { label: "失败", color: "error" },
};

type SyncRun = {
  id: number;
  actor: string;
  cursor: number | null;
  outcome: keyof typeof outcomeTags;
  failureCode: keyof typeof failureText | null;
  created: number;
  revised: number;
  deleted: number;
  skipped: number;
  startedAt: string;
  finishedAt: string;
};

type SyncHistory = { runs: SyncRun[]; nextBefore: number | null; activeFailure: SyncRun | null };

function RunDetails({ run }: { run: SyncRun }) {
  const tag = outcomeTags[run.outcome];
  return (
    <Space direction="vertical" size={4} style={{ minWidth: 0 }}>
      <Space wrap>
        <Tag color={tag.color}>{tag.label}</Tag>
        <Typography.Text style={{ overflowWrap: "anywhere" }}>操作人 {run.actor}</Typography.Text>
        {run.cursor !== null && <Typography.Text>批次游标 {run.cursor}</Typography.Text>}
      </Space>
      <Typography.Text type="secondary">
        {new Date(run.finishedAt).toLocaleString("zh-CN")}
      </Typography.Text>
      {run.outcome === "SUCCEEDED" && (
        <Typography.Text>新增 {run.created} · 修订 {run.revised} · 回收 {run.deleted} · 跳过 {run.skipped}</Typography.Text>
      )}
      {run.failureCode && <Typography.Text>{failureText[run.failureCode]}</Typography.Text>}
    </Space>
  );
}

export default function Connectors({ libraries }: { libraries: Library[] }) {
  const client = useQueryClient();
  const status = useQuery({
    queryKey: ["connector-status"],
    queryFn: () => api<ConnectorStatus>("/admin/connectors"),
    retry: false,
    gcTime: 0,
  });
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<{ ok: boolean; text: string }>();
  const data = status.isError ? undefined : status.data;
  const library = libraries.find(entry => entry.id === data?.libraryId);
  const [before, setBefore] = useState<number>();
  const history = useQuery({
    queryKey: ["connector-history", data?.libraryId, data?.sourceId, before],
    queryFn: () => api<SyncHistory>("/admin/connectors/runs" + (before ? "?before=" + before : "")),
    enabled: !!data?.configured,
    retry: false,
    gcTime: 0,
  });
  const historyData = history.isError ? undefined : history.data;
  const failure = historyData?.activeFailure;

  async function sync() {
    setBusy(true);
    setNotice(undefined);
    try {
      const batch = await api<Batch>("/admin/connectors/sync", { method: "POST" });
      setNotice({ ok: true, text: batch.replay ? "此批次已处理，未重复导入" : "本批同步完成" });
      await Promise.all([
        client.invalidateQueries({ queryKey: ["libraries"] }),
        client.invalidateQueries({ queryKey: ["documents"] }),
      ]);
    } catch (failure) {
      setNotice({ ok: false, text: (failure as Error).message });
    } finally {
      setBefore(undefined);
      await Promise.all([
        status.refetch(),
        client.invalidateQueries({ queryKey: ["connector-history"] }),
      ]);
      setBusy(false);
    }
  }

  return (
    <Space direction="vertical" size={16} style={{ display: "flex", minWidth: 0 }}>
      <Alert
        type="info"
        showIcon
        message="从部署时批准的数据源读取增量清单"
        description="新增资料进入草稿，内容变化生成待处理的修订草稿，源端删除会将资料移入回收站。"
      />
      <Card title="只读目录连接器">
        <Space direction="vertical" size={12} style={{ display: "flex" }}>
          {status.isPending && <Spin />}
          {status.isError && <Alert
            showIcon
            type="error"
            message="数据源状态读取失败"
            description={(status.error as Error).message}
            action={<Button onClick={() => void status.refetch()}>刷新</Button>}
          />}
          {data && !data.configured && <Typography.Text>等待部署人员配置批准的源目录和目标知识库</Typography.Text>}
          {data?.configured && <>
            <Space wrap>
              <Tag color={data.active ? "success" : "default"}>{data.active ? "可同步" : "当前不可同步"}</Tag>
              <Typography.Text>数据源 {data.sourceId}</Typography.Text>
              <Typography.Text>知识库 {library?.name ?? data.libraryId}</Typography.Text>
            </Space>
            <Button type="primary" onClick={() => void sync()} loading={busy} disabled={!data.active}
              style={{ alignSelf: "flex-start" }}>
              同步下一批
            </Button>
          </>}
          {data?.configured && notice && <Alert
            showIcon
            type={notice.ok ? "success" : "error"}
            message={notice.ok ? notice.text : "同步失败"}
            description={notice.ok ? undefined : notice.text}
          />}
        </Space>
      </Card>
      {data?.configured && failure?.failureCode && <Alert
        showIcon
        type="error"
        message="数据源故障待处理"
        description={failureText[failure.failureCode]}
      />}
      {data?.configured && <Card title="最近一次提交">
        {data.lastBatch ? <Space direction="vertical">
          <Typography.Text>游标 {data.lastBatch.cursor}</Typography.Text>
          <Space wrap>
            <Tag>新增 {data.lastBatch.created}</Tag>
            <Tag>修订 {data.lastBatch.revised}</Tag>
            <Tag>回收 {data.lastBatch.deleted}</Tag>
            <Tag>跳过 {data.lastBatch.skipped}</Tag>
          </Space>
          <Typography.Text type="secondary">{new Date(data.lastBatch.completedAt).toLocaleString("zh-CN")}</Typography.Text>
        </Space> : <Typography.Text type="secondary">暂无成功批次</Typography.Text>}
      </Card>}
      {data?.configured && <Card title="同步记录">
        {history.isPending && <Spin aria-label="正在读取同步记录" />}
        {history.isError && <Alert
          showIcon
          type="error"
          message="同步记录读取失败"
          action={<Button onClick={() => void history.refetch()}>刷新记录</Button>}
        />}
        {historyData && <Space direction="vertical" size={12} style={{ display: "flex" }}>
          <List size="small" dataSource={historyData.runs} rowKey="id"
            locale={{ emptyText: "暂无同步记录" }}
            renderItem={run => <List.Item><RunDetails run={run} /></List.Item>}
          />
          <Space wrap>
            {before && <Button onClick={() => setBefore(undefined)} disabled={busy}>返回最新</Button>}
            {historyData.nextBefore !== null && <Button
              onClick={() => setBefore(historyData.nextBefore ?? undefined)}
              disabled={busy}
            >查看更早记录</Button>}
          </Space>
        </Space>}
      </Card>}
    </Space>
  );
}
