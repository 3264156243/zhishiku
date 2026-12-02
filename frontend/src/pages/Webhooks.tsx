import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Card, Empty, List, Popconfirm, Select, Space, Spin, Tag, Typography } from "antd";
import { api, json } from "../api";
import type { Library } from "../api";
import { hasPermission } from "../permissions";

type Subscription = { configured: boolean; enabled: boolean; active: boolean; version: number };
type Delivery = {
  eventId: string;
  type: string;
  occurredAt: string;
  state: string;
  totalAttempts: number;
  manualRetries: number;
  nextAttemptAt: string;
  lastHttpStatus: number | null;
};

const events: Record<string, string> = {
  DOCUMENT_PARSE_SUCCEEDED: "资料解析成功",
  DOCUMENT_PARSE_FAILED: "资料解析失败",
  DOCUMENT_APPROVED: "资料审核通过",
  DOCUMENT_REJECTED: "资料审核退回",
  CONNECTOR_SYNC_COMPLETED: "数据源同步完成",
  CONNECTOR_SYNC_FAILED: "数据源同步失败",
};

const states: Record<string, [string, string]> = {
  QUEUED: ["待投递", "default"],
  RUNNING: ["投递中", "processing"],
  RETRY_WAIT: ["等待重试", "warning"],
  SUCCEEDED: ["已送达", "success"],
  FAILED: ["投递失败", "error"],
  CANCELLED: ["已取消", "default"],
};

function localTime(value: string) {
  return new Date(value).toLocaleString("zh-CN");
}

export default function Webhooks({ libraries }: { libraries: Library[] }) {
  const { message } = App.useApp();
  const [selected, setSelected] = useState<number>();
  const [busy, setBusy] = useState(false);
  const manageable = libraries.filter(library => hasPermission(library, "MANAGE"));
  const library = manageable.find(entry => entry.id === selected);
  const root = `/admin/webhooks/${library?.id}`;
  const query = useQuery({
    queryKey: ["webhooks", library?.id],
    queryFn: async () => {
      const [settings, deliveries] = await Promise.all([
        api<Subscription>(root),
        api<Delivery[]>(root + "/deliveries"),
      ]);
      return { settings, deliveries };
    },
    enabled: !!library,
    refetchInterval: 3000,
    retry: false,
  });

  async function mutate(work: () => Promise<unknown>, confirmation: string) {
    setBusy(true);
    try {
      await work();
      message.success(confirmation);
    } catch (err) {
      message.error((err as Error).message);
    } finally {
      await query.refetch();
      setBusy(false);
    }
  }

  const data = library && !query.isError ? query.data : undefined;
  const settings = data?.settings;
  function change(enabled: boolean) {
    if (!settings) return;
    return mutate(
      () => api(root, json("PUT", { version: settings.version, enabled })),
      enabled ? "回调授权已保存" : "回调已停用",
    );
  }

  return (
    <Space direction="vertical" size={16} style={{ display: "flex", minWidth: 0 }}>
      <Alert
        type="info"
        showIcon
        message="将资料解析、审核和数据源同步事件发送给部署时指定的系统"
        description="通知包含事件编号、类型、发生时间和知识库编号。接收地址和签名密钥由部署人员配置。"
      />
      <Card>
        <Space direction="vertical" size={12} style={{ display: "flex" }}>
          <label htmlFor="webhook-library">选择有管理权限的知识库</label>
          <Select
            id="webhook-library"
            aria-label="选择有管理权限的知识库"
            style={{ width: "100%", maxWidth: 420 }}
            placeholder="请选择知识库"
            value={library?.id}
            onChange={setSelected}
            disabled={busy || !manageable.length}
            options={manageable.map(entry => ({ value: entry.id, label: entry.name }))}
          />
          {manageable.length === 0 && <Typography.Text type="secondary">当前没有可管理的知识库</Typography.Text>}
          {query.isError && library && (
            <Alert type="error" message="回调状态读取失败" description={(query.error as Error).message}
              action={<Button onClick={() => void query.refetch()}>刷新</Button>} />
          )}
          {library && query.isPending && <Spin />}
          {settings && (
            <Space wrap>
              <Tag color={settings.active ? "success" : "default"}>
                {settings.active ? "回调已启用" : settings.enabled ? "订阅待重新授权" : "回调已停用"}
              </Tag>
              {!settings.configured && <Typography.Text type="secondary">等待部署人员配置回调</Typography.Text>}
              {settings.configured && library?.state === "ACTIVE" && !settings.active && (
                <Button type="primary" disabled={busy} onClick={() => void change(true)}>
                  {settings.enabled ? "重新授权回调" : "启用回调"}
                </Button>
              )}
              {settings.enabled && (
                <Popconfirm title="停用此知识库的回调？" description="仍在等待的投递会取消。"
                  onConfirm={() => change(false)}>
                  <Button disabled={busy}>停用回调</Button>
                </Popconfirm>
              )}
            </Space>
          )}
        </Space>
      </Card>
      {data && settings && (
        <Card title="最近的投递" extra={<Button disabled={busy} onClick={() => void query.refetch()}>刷新</Button>}>
          {data.deliveries.length === 0 ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无事件" />
          ) : (
            <List
              dataSource={data.deliveries}
              pagination={data.deliveries.length > 10 ? { pageSize: 10, size: "small", showSizeChanger: false } : false}
              renderItem={event => (
                <List.Item>
                  <Space direction="vertical" style={{ width: "100%", minWidth: 0 }}>
                    <Space wrap>
                      <Typography.Text strong>{events[event.type] ?? event.type}</Typography.Text>
                      <Tag color={states[event.state]?.[1]}>{states[event.state]?.[0] ?? event.state}</Tag>
                      {settings.active && event.state === "FAILED" && event.manualRetries < 3 && (
                        <Popconfirm title="使用原事件编号重新投递？" onConfirm={() => mutate(
                          () => api(root + `/deliveries/${event.eventId}/retry`, { method: "POST" }),
                          "事件已重新排队",
                        )}>
                          <Button size="small" disabled={busy}>手动重投</Button>
                        </Popconfirm>
                      )}
                    </Space>
                    <Typography.Text type="secondary">
                      {localTime(event.occurredAt)} · 累计尝试 {event.totalAttempts} 次 · 手动重投 {event.manualRetries}/3
                      {event.lastHttpStatus !== null ? ` · HTTP ${event.lastHttpStatus}` : ""}
                      {event.state === "RETRY_WAIT" ? ` · 下次尝试 ${localTime(event.nextAttemptAt)}` : ""}
                    </Typography.Text>
                    <Typography.Text copyable style={{ overflowWrap: "anywhere" }}>{event.eventId}</Typography.Text>
                  </Space>
                </List.Item>
              )}
            />
          )}
        </Card>
      )}
    </Space>
  );
}
