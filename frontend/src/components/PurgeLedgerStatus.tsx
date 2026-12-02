import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Space } from "antd";
import { api } from "../api";

type Status = { state: string; attempts: number; lastCode: string | null; syncedAt: string | null;
  nextAttemptAt: string | null; workerOnline: boolean };

export default function PurgeLedgerStatus({ documentId }: { documentId: number }) {
  const { message } = App.useApp();
  const [busy, setBusy] = useState(false), [error, setError] = useState("");
  const query = useQuery({ queryKey: ["purge-ledger", documentId],
    queryFn: ({ signal }) => api<Status>(`/documents/${documentId}/purge/ledger`, { signal }),
    gcTime: 0, retry: false, refetchInterval: 5000 });
  if (query.isError) return <Alert type="warning" showIcon message="销毁台账状态暂不可用"
    description="同步情况已隐藏，请重新核对。" action={<Button onClick={() => void query.refetch()}>重新核对</Button>} />;
  if (!query.data) return <Alert type="info" message="正在核对销毁台账" />;
  const status = query.data;
  if (status.state === "SYNCED") return <Alert type={status.workerOnline ? "success" : "warning"} showIcon
    message={status.workerOnline ? "销毁台账已同步" : "销毁台账曾同步，当前服务暂不可用"}
    description={`同步时间：${status.syncedAt ? new Date(status.syncedAt).toLocaleString("zh-CN") : "已确认"}。${status.workerOnline ? "恢复历史备份时仍需按恢复流程核对最新台账。" : "请联系运维人员核查同步服务和台账存储。"}`} />;
  return <Space direction="vertical" style={{ width: "100%" }}>
    <Alert type="warning" showIcon message="销毁台账尚未同步"
      description={!status.workerOnline ? "同步服务暂不可用，请联系运维人员核查。在线销毁已经完成。"
        : status.lastCode ? "后台同步遇到异常，将自动重试。在线销毁已经完成；若持续失败，请联系运维人员。"
        : "后台正在等待同步。在线销毁已经完成，请稍后核对台账状态。"} />
    <Button loading={busy} disabled={busy} onClick={async () => {
      setBusy(true); setError("");
      try { await api(`/documents/${documentId}/purge/ledger/retry`, { method: "POST" });
        message.success("已申请重试，请稍后核对同步状态"); await query.refetch();
      } catch (failure) { setError((failure as Error).message); } finally { setBusy(false); }
    }}>申请台账同步重试</Button>
    {error && <Alert type="error" message={error} />}
  </Space>;
}
