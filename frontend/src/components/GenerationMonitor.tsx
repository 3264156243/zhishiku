import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Space, Table, Tag } from "antd";
import { api } from "../api";

interface Attempt { id: number; requestKey: string; state: string; startedAt: string; deadlineAt: string; finishedAt: string | null; reason: string | null }
const activeStates = ["PREPARING", "GENERATING", "CANCEL_REQUESTED"];
const labels: Record<string, string> = { PREPARING: "准备中", GENERATING: "生成中", CANCEL_REQUESTED: "正在停止", CANCELLED: "已停止", SUCCEEDED: "已完成", FAILED: "失败", REJECTED: "身份或内容已变化", TIMED_OUT: "已超时" };
const reasons: Record<string, string> = { USER_STOP: "用户停止", CONNECTION_CLOSED: "连接已断开，请查看会话后重试", DEADLINE: "超过处理时限", AUTH_OR_STATE_CHANGED: "身份、权限或版本变化", REQUEST_FAILED: "请求未完成，请以新尝试重试" };

export default function GenerationMonitor({ conversation, pending, onActiveChange, onChanged }: {
  conversation: number; pending?: string; onActiveChange: (value: boolean) => void; onChanged: () => Promise<void>;
}) {
  const [open, setOpen] = useState(false), [stopping, setStopping] = useState(false);
  const { message } = App.useApp(), cache = useQueryClient();
  const records = useQuery({
    queryKey: ["conversation-generations", conversation],
    queryFn: ({ signal }) => api<Attempt[]>(`/conversations/${conversation}/generations`, { signal }),
    refetchInterval: query => query.state.data?.some(row => activeStates.includes(row.state)) ? 1000 : pending ? 500 : 5000,
    retry: false, gcTime: 0,
  });
  const active = records.isError ? undefined : records.data?.find(row => activeStates.includes(row.state));
  useEffect(() => { onActiveChange(!!active); return () => onActiveChange(false); }, [active?.id, onActiveChange]);
  async function stop() {
    if (!active || stopping) return;
    setStopping(true);
    try {
      const result = await api<Attempt>(`/conversations/${conversation}/generations/${active.requestKey}/cancel`, { method: "POST" });
      await cache.invalidateQueries({ queryKey: ["conversation-generations", conversation] });
      if (result.state === "SUCCEEDED") message.info("本次已经完成，回答已保存");
      await onChanged();
    } catch (e) { message.error((e as Error).message); }
    finally { setStopping(false); }
  }
  return <>
    <Space wrap size="small">
      <Button type="text" onClick={() => setOpen(true)}>生成记录</Button>
      {active && <Tag color="processing" role="status">{labels[active.state]}</Tag>}
      {active && <Button danger loading={stopping} disabled={stopping || active.state === "CANCEL_REQUESTED"} onClick={() => void stop()}>停止生成</Button>}
    </Space>
    <Drawer title="生成记录" open={open} onClose={() => setOpen(false)} width={620} styles={{ wrapper: { maxWidth: "100vw" } }}>
      <p>每次尝试分别记录。停止不代表模型未消耗资源，实际用量以调用台账为准。</p>
      {records.isError ? <Alert type="error" message="生成记录读取失败，旧记录已隐藏" action={<Button onClick={() => void records.refetch()}>重试</Button>} /> :
        <Table<Attempt> rowKey="id" size="small" loading={records.isFetching && !records.data} dataSource={records.data ?? []}
          pagination={{ pageSize: 10, hideOnSinglePage: true }} columns={[
            { title: "状态", dataIndex: "state", render: state => <Tag color={state === "SUCCEEDED" ? "success" : state === "FAILED" || state === "REJECTED" ? "error" : undefined}>{labels[state] ?? state}</Tag> },
            { title: "时间", render: (_, row) => <div><time dateTime={row.startedAt}>{new Date(row.startedAt).toLocaleString()}</time>{row.finishedAt && <div className="muted">结束 {new Date(row.finishedAt).toLocaleTimeString()}</div>}</div> },
            { title: "说明", render: (_, row) => row.reason ? reasons[row.reason] ?? "请求未完成" : activeStates.includes(row.state) ? "处理中" : "回答已保存" },
          ]} />}
    </Drawer>
  </>;
}
