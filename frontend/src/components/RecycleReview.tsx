import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Descriptions, Drawer, Space, Spin, Tag } from "antd";
import { api, json } from "../api";

type Review = {
  documentVersion: number; title: string; filename: string; deletedAt: string;
  restoreUntil: string; serverTime: string; restorable: boolean; libraryState: string;
  logicalBytes: number; retainedVersions: number; unfinishedVersions: number;
  searchChunks: number; retainedVectorChunks: number; unfinishedTasks: number;
  hold: { active: boolean; reason: string | null; changedBy: string | null; changedAt: string | null };
};
const time = (value: string) => new Date(value).toLocaleString("zh-CN");

export default function RecycleReview({ documentId, onChanged, onPurge }: { documentId: number; onChanged: () => Promise<void>; onPurge: () => void }) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false), [busy, setBusy] = useState(false), [error, setError] = useState("");
  const [opening, setOpening] = useState(0);
  const review = useQuery({
    queryKey: ["recycle-review", documentId, opening],
    queryFn: ({ signal }) => api<Review>(`/documents/${documentId}/recycle-review`, { signal }),
    enabled: open, refetchInterval: open ? 5000 : false, retry: false, gcTime: 0,
  });
  const data = !review.isError && review.isFetchedAfterMount ? review.data : undefined;
  async function restore() {
    if (!data || busy) return;
    setBusy(true); setError("");
    try {
      await api(`/documents/${documentId}/restore`, json("POST", { version: data.documentVersion }));
      await onChanged(); setOpen(false); message.success("资料已恢复");
    } catch (failure) { setError((failure as Error).message); await review.refetch(); }
    finally { setBusy(false); }
  }
  return <>
    <Button type="link" onClick={() => { setError(""); setOpening(value => value + 1); setOpen(true); }}>保留与恢复</Button>
    <Drawer title="保留与恢复核对" open={open} onClose={() => { if (!busy) setOpen(false); }}
      width="min(560px, 100vw)" destroyOnHidden zIndex={1200}>
      {review.isError ? <Alert type="error" showIcon message="核对信息暂不可用，内容已隐藏"
        description={review.error.message} action={<Button onClick={() => void review.refetch()}>重新核对</Button>} />
        : !data ? <Spin aria-label="正在核对保留信息" /> : <Space direction="vertical" size="large" style={{ width: "100%" }}>
          <div><h3 style={{ marginTop: 0, overflowWrap: "anywhere" }}>{data.title}</h3>
            <Tag color={data.restorable ? "green" : "orange"}>{data.restorable ? "可恢复" : data.libraryState !== "ACTIVE" ? "知识库只读" : "已过恢复期"}</Tag>
            {data.hold.active && <Tag color="gold">保留冻结中</Tag>}
          </div>
          {data.hold.active && <Alert type="warning" showIcon message="冻结资料仍按正常期限恢复，不能清理其保留内容"
            description={<div style={{ overflowWrap: "anywhere", whiteSpace: "pre-wrap" }}>{data.hold.reason}</div>} />}
          <Descriptions title="恢复范围" column={1} size="small" bordered items={[
            { key: "file", label: "原件", children: <span style={{ overflowWrap: "anywhere" }}>{data.filename}</span> },
            { key: "deleted", label: "移入回收站", children: time(data.deletedAt) },
            { key: "until", label: "恢复截止", children: time(data.restoreUntil) },
            { key: "now", label: "服务器时间", children: time(data.serverTime) },
            { key: "versions", label: "保留版本", children: `${data.retainedVersions} 个（未完成修订 ${data.unfinishedVersions} 个）` },
            { key: "bytes", label: "逻辑占用", children: `${data.logicalBytes.toLocaleString("zh-CN")} 字节` },
          ]} />
          <Descriptions title="检索与处理" column={1} size="small" bordered items={[
            { key: "search", label: "全文索引片段", children: data.searchChunks },
            { key: "vectors", label: "保留向量片段", children: `${data.retainedVectorChunks}（回收期间不可检索）` },
            { key: "tasks", label: "仍在处理任务", children: data.unfinishedTasks },
          ]} />
          <p style={{ color: "var(--text-muted)", margin: 0 }}>恢复后保留原白名单和来源约束，已发布正文重新进入全文索引。取消的解析任务需在恢复后手动重试。逻辑占用包含未清理版本，不等于磁盘占用；本次核对不清理任何资料。</p>
          {error && <Alert type="error" showIcon message={error} />}
          <Button type="primary" disabled={!data.restorable || busy} loading={busy} onClick={() => void restore()}>恢复这份资料</Button>
          {!data.restorable && data.libraryState === "ACTIVE" && <Button danger onClick={() => { setOpen(false); onPurge(); }}>预演永久删除</Button>}
        </Space>}
    </Drawer>
  </>;
}
