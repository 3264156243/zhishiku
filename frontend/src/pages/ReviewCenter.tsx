import { Alert, Button, Card, Empty, Segmented, Space, Spin, Tag } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "../api";
import "./ReviewCenter.css";
import ReviewReminder from "../components/ReviewReminder";

type Entry = {
  documentId: number; revision: number; title: string; filename: string;
  library: string; submitter: string; state: "PENDING" | "DRAFT"; reason?: string;
};
type Page = { items: Entry[]; nextBefore: number | null };
type View = "incoming" | "mine" | "manage";

export default function ReviewCenter({ read, initialView = "incoming" }: { read: (id: number, revision: number) => void; initialView?: View }) {
  const [view, setView] = useState<View>(initialView);
  const [cursors, setCursors] = useState<number[]>([]);
  const before = cursors.at(-1);
  const reviews = useQuery({
    queryKey: ["review-queue", view, before],
    queryFn: ({ signal }) => api<Page>(`/reviews?view=${view}${before ? `&before=${before}` : ""}`, { signal }),
    gcTime: 0, retry: false, refetchInterval: 5000, refetchOnWindowFocus: "always",
  });
  return (
    <section aria-label="审核列表" className="review-center">
      <p className="muted">审核资料首次发布与内容修订。送审人可以查看待审状态和退回原因。</p>
      <Space wrap>
        <Segmented<View> aria-label="审核范围" value={view} onChange={(value) => { setView(value); setCursors([]); }}
          options={[{ value: "incoming", label: "待我审核" }, { value: "mine", label: "我提交的" }, { value: "manage", label: "管理待审" }]} />
        <Button onClick={() => void reviews.refetch()} loading={reviews.isFetching}>刷新</Button>
      </Space>
      {reviews.isError ? <Alert type="error" message={reviews.error.message} />
        : reviews.isPending ? <Spin aria-label="加载审核列表" />
        : reviews.data.items.length === 0 ? (
          <Empty description={view === "incoming" ? "当前没有可由你处理的审核" : view === "manage" ? "当前没有你有权管理的待审资料" : "当前没有待审或被退回的送审资料"} />
        ) : reviews.data.items.map((entry) => (
          <Card size="small" key={`${entry.documentId}:${entry.revision}`}>
            <div className="review-entry">
              <div>
                <strong>{entry.title}</strong>
                <p className="muted">{entry.library} · {entry.filename} · {entry.revision ? `修订 V${entry.revision}` : "首次发布"} · {entry.submitter}</p>
                {entry.reason && <p className="review-reason">退回原因：{entry.reason}</p>}
              </div>
              <Space wrap>
                <Tag color={entry.state === "PENDING" ? "gold" : "orange"}>{entry.state === "PENDING" ? "待审核" : "已退回"}</Tag>
                <Button onClick={() => read(entry.documentId, entry.revision)}>{view === "incoming" ? "打开审核" : "查看资料"}</Button>
                {view === "mine" && entry.state === "PENDING" && <ReviewReminder id={entry.documentId} revision={entry.revision} />}
              </Space>
            </div>
          </Card>
        ))}
      {(before || reviews.data?.nextBefore) && (
        <Space>
          <Button disabled={!before} onClick={() => setCursors(cursors.slice(0, -1))}>上一页</Button>
          <Button disabled={reviews.isError || !reviews.data?.nextBefore}
            onClick={() => { if (reviews.data?.nextBefore) setCursors([...cursors, reviews.data.nextBefore]); }}>下一页</Button>
        </Space>
      )}
    </section>
  );
}
