import { Alert, Button, Empty, Space, Spin } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";
import { api, ApiError } from "../api";
import "../components/DocumentComments.css";

interface Notice {
  id: number;
  createdAt: string;
}

interface NoticePage {
  items: Notice[];
  nextBefore: number | null;
}

export default function CommentMentions({ read }: { read: (document: number, comment: number, signal: AbortSignal) => Promise<void> }) {
  const [before, setBefore] = useState<number>();
  const [opening, setOpening] = useState<number>();
  const [openError, setOpenError] = useState("");
  const request = useRef<AbortController>(undefined);
  useEffect(() => () => request.current?.abort(), []);
  const notices = useQuery({
    queryKey: ["comment-mentions", before],
    queryFn: ({ signal }) => api<NoticePage>(
      before === undefined ? "/comment-mentions" : `/comment-mentions?before=${before}`, { signal }),
  });
  const data = notices.isError ? undefined : notices.data;

  async function open(id: number) {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    setOpening(id);
    setOpenError("");
    try {
      const target = await api<{ documentId: number; commentId: number }>(`/comment-mentions/${id}/target`, { signal });
      if (!signal.aborted) await read(target.documentId, target.commentId, signal);
    } catch (error) {
      if (signal.aborted) return;
      setOpenError(error instanceof ApiError && error.status === 404
        ? "关联评论当前不可访问。"
        : "暂时无法打开通知，请稍后重试。");
    } finally {
      if (!signal.aborted) setOpening(undefined);
    }
  }

  return (
    <section className="mention-inbox" aria-label="评论提及通知">
      <Alert showIcon type="info" message="评论中有人提及你时，通知会显示在这里。打开通知时检查你当前的资料阅读权限。" />
      <Button loading={notices.isFetching} onClick={() => { setOpenError(""); void notices.refetch(); }}>刷新通知</Button>
      {openError && <Alert showIcon type="warning" message={openError} />}
      {notices.isError ? <Alert showIcon type="error" message={(notices.error as Error).message} />
        : !data ? <Spin aria-label="正在读取通知" />
        : data.items.length === 0 ? <Empty description="暂无提及通知" />
        : <ul aria-label="提及通知列表">
          {data.items.map((item) => (
            <li key={item.id}>
              <div><strong>你在一条评论中被提及</strong>
                <div className="muted"><time dateTime={item.createdAt}>{new Date(item.createdAt).toLocaleString()}</time></div>
              </div>
              <Button aria-label="查看关联评论" loading={opening === item.id} disabled={opening !== undefined && opening !== item.id}
                onClick={() => void open(item.id)}>查看关联评论</Button>
            </li>
          ))}
        </ul>}
      <Space wrap>
        {before !== undefined && <Button disabled={opening !== undefined} onClick={() => setBefore(undefined)}>返回最新通知</Button>}
        {data?.nextBefore != null && <Button disabled={opening !== undefined} onClick={() => setBefore(data.nextBefore!)}>查看较早通知</Button>}
      </Space>
    </section>
  );
}
