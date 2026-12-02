import { useEffect, useState } from "react";
import { Alert, App, Button, List, Space, Typography } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json } from "../api";

type Snapshot = { id: string; documents: number; chunks: number; createdAt: string };
type Entry = { snapshot: Snapshot; complete: boolean };
type Preview = { snapshot: Snapshot; canRestore: boolean; blockers: string[]; token: string | null };

export default function EmbeddingLibrarySnapshots({ library, active, refresh }: {
  library: number; active: boolean; refresh: () => Promise<void>;
}) {
  const { message, modal } = App.useApp();
  const queryClient = useQueryClient();
  const [busy, setBusy] = useState(false);
  const [requested, setRequested] = useState<string>();
  const [error, setError] = useState<string>();
  const path = `/admin/embedding-index/libraries/${library}/snapshots`;
  const records = useQuery({
    queryKey: ["embedding-library-snapshots", library],
    queryFn: ({ signal }) => api<Entry[]>(path, { signal }),
    enabled: active, retry: false, refetchInterval: active && !busy ? 5000 : false,
  });
  const permitted = active && !records.isError && records.isSuccess;
  const eligible = permitted && records.data.some(item => item.complete && item.snapshot.id === requested);
  const preview = useQuery({
    queryKey: ["embedding-library-snapshot-preview", library, requested],
    queryFn: ({ signal }) => api<Preview>(`${path}/${requested}/preview`, { method: "POST", signal }),
    enabled: !busy && eligible, retry: false, refetchInterval: eligible && !busy ? 5000 : false,
  });
  const visible = eligible && !preview.isError ? preview.data : undefined;

  useEffect(() => {
    if (!active || records.isError) setRequested(undefined);
    if (!active) setError(undefined);
  }, [active, records.isError]);

  async function change(action: "save" | "restore" | "delete", snapshot?: Snapshot, token?: string) {
    setRequested(undefined);
    setBusy(true);
    setError(undefined);
    try {
      if (action === "save") {
        const saved = await api<Snapshot>(path, { method: "POST" });
        message.success(`已保存 ${saved.documents} 份资料的索引快照`);
      } else if (action === "restore" && snapshot) {
        const restored = await api<{ documents: number }>(`${path}/${snapshot.id}/restore`, json("POST", { token }));
        message.success(`已恢复 ${restored.documents} 份资料的索引`);
        await refresh();
      } else if (action === "delete" && snapshot) {
        await api(`${path}/${snapshot.id}`, { method: "DELETE" });
        message.success("已移除整库快照记录");
      }
      await queryClient.invalidateQueries({ queryKey: ["embedding-snapshots"] });
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "操作未完成，请重新核对");
    } finally {
      await records.refetch();
      setBusy(false);
    }
  }

  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    <Typography.Text type="secondary">保存当前参与检索的全部索引，可在切换前保留恢复点。每库最多 10 份整库快照。</Typography.Text>
    {records.isError ? <Alert type="error" showIcon message="无法读取整库快照"
      action={<Button size="small" onClick={() => void records.refetch()}>重试</Button>} /> : <>
      <Button disabled={!permitted || busy} onClick={() => void change("save")}>保存整库快照</Button>
      <List loading={records.isPending}
        dataSource={active ? records.data ?? [] : []}
        locale={{ emptyText: "尚未保存整库快照" }}
        renderItem={({ snapshot, complete }) => <List.Item key={snapshot.id}>
          <Space direction="vertical" size={4} style={{ width: "100%" }}>
            <time dateTime={snapshot.createdAt}>{new Date(snapshot.createdAt).toLocaleString()}</time>
            <Typography.Text type="secondary">{snapshot.documents} 份资料 · {snapshot.chunks} 段索引
              {!complete && " · 成员已缺失"} </Typography.Text>
            <Space wrap>
              <Button size="small" disabled={!permitted || busy || !complete}
                loading={requested === snapshot.id && preview.isFetching}
                onClick={() => {
                  setError(undefined);
                  setRequested(snapshot.id);
                  if (requested === snapshot.id) void preview.refetch();
                }}>核对恢复条件</Button>
              <Button size="small" danger disabled={!permitted || busy} onClick={() => modal.confirm({
                title: "移除此整库快照？", okText: "移除", cancelText: "返回",
                okButtonProps: { danger: true },
                content: "移除后将无法从这条记录发起整库恢复。各资料的快照仍可单独管理。",
                onOk: () => change("delete", snapshot),
              })}>移除整库快照</Button>
            </Space>
            {requested === snapshot.id && preview.isError && <Alert type="error" showIcon
              message="无法核对恢复条件" description="请重新核对此快照。" />}
            {visible?.snapshot.id === snapshot.id && <Space direction="vertical" size="small"
              aria-label="整库恢复核对" style={{ width: "100%", marginTop: 8 }}>
              <Alert type={visible.canRestore ? "info" : "warning"} showIcon
                message={visible.canRestore ? "整库恢复条件核对通过" : "此快照当前无法恢复"}
                description={visible.canRestore
                  ? `确认后将一并替换 ${snapshot.documents} 份资料的索引。恢复使用已保存的向量，无需调用模型。`
                  : visible.blockers.join("。")} />
              <Space wrap>
                {visible.canRestore && visible.token && <Button type="primary" disabled={busy || preview.isFetching}
                  onClick={() => void change("restore", snapshot, visible.token ?? undefined)}>确认恢复整库索引</Button>}
                <Button disabled={busy} onClick={() => setRequested(undefined)}>结束核对</Button>
              </Space>
            </Space>}
          </Space>
        </List.Item>} />
    </>}
    {permitted && error && <Alert type="error" showIcon message={error} />}
  </Space>;
}
