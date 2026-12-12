import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Badge, Button, Drawer, Empty, Segmented, Skeleton, Space, Tag } from "antd";
import { BellOutlined, ReloadOutlined, ArrowRightOutlined } from "@ant-design/icons";
import { api } from "../api";
import type { Library } from "../api";
import "./WorkspaceOverview.css";
import { filterNotices, noticeCursor, noticeSignal } from "../noticeFilters";

interface Notice { key: string; kind: string; title: string; detail: string; documentId: number | null; revision: number | null; mentionId: number | null; read: boolean; accessRequestId?: number | null; libraryId?: number | null }
interface Signals { nextCursor?: string | null; asOf: string; incoming: number; incomingMore: boolean; returned: number; submissionsMore: boolean; governance: number; mentions: number; mentionsMore: boolean; accessRequests?: number; accessRequestsMore?: boolean; items: Notice[] }
function useSignals(enabled = true, cursor?: string) {
  return useQuery({ queryKey: cursor ? ["workspace-signals", cursor] : ["workspace-signals"], queryFn: ({ signal }) => api<Signals>("/workspace/signals" + noticeCursor(cursor), { signal: noticeSignal(signal) }),
    enabled, retry: false, refetchOnReconnect: "always", refetchInterval: enabled ? 5000 : false, gcTime: 0 });
}
const labels: Record<string, string> = { SYNC_FAILED: "同步失败", REVIEW: "待审核", RETURNED: "已退回", GOVERNANCE: "有效期提醒", MENTION: "评论提及", ACCESS_REQUEST: "访问审批", ACCESS_RESULT: "申请结果", PARSE_RESULT: "解析结果", REVIEW_REMINDER: "审核催办" };

type OpenAccessRequests = (view: "mine" | "incoming", libraryId?: number, requestId?: number, signal?: AbortSignal) => Promise<boolean>;

export function NotificationCenter({ enabled, read, openAccessRequests, openConnectors }: { openConnectors: () => Promise<boolean>; enabled: boolean; openAccessRequests?: OpenAccessRequests; read: (id: number, comment?: number, signal?: AbortSignal, match?: undefined, revision?: number) => Promise<void> }) {
  const [open, setOpen] = useState(false);
  const [filter, setFilter] = useState("全部");
  const [busy, setBusy] = useState<string>();
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  const [pages, setPages] = useState<string[]>([]);
  const cursor = pages.at(-1);
  const first = useSignals(enabled);
  const older = useSignals(enabled && open && !!cursor, cursor);
  const query = cursor ? older : first;
  const rows = filterNotices(query.data?.items ?? [], filter);
  const cache = useQueryClient();
  const { message } = App.useApp();
  const data = query.isError ? undefined : query.data;
  const unread = !first.isError && first.data?.items.some(i => !i.read);
  async function mark(item: Notice) {
    await api(`/workspace/notifications/${item.key}/read` + noticeCursor(cursor), { method: "POST", signal: noticeSignal() });
    await cache.invalidateQueries({ queryKey: ["workspace-signals"] });
  }
  async function openItem(item: Notice) {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setBusy(item.key);
    try {
      if (item.kind === "SYNC_FAILED") {
        if (!await openConnectors()) return;
      } else if (item.accessRequestId != null) {
        if (!openAccessRequests || !await openAccessRequests(item.kind === "ACCESS_REQUEST" ? "incoming" : "mine", item.libraryId ?? undefined, item.accessRequestId, controller.signal)) return;
      } else if (item.mentionId !== null) {
        const target = await api<{ documentId: number; commentId: number }>(`/comment-mentions/${item.mentionId}/target`, { signal: controller.signal });
        await read(target.documentId, target.commentId, controller.signal);
      } else if (item.documentId !== null) await read(item.documentId, undefined, controller.signal, undefined, item.revision ?? 0);
      if (controller.signal.aborted) return;
      await mark(item);
      if (!controller.signal.aborted) setOpen(false);
    } catch (error) { if (!controller.signal.aborted && (error as Error).name !== "AbortError") message.error((error as Error).message); }
    finally { if (request.current === controller) { request.current = null; setBusy(undefined); } }
  }
  return <>
    <Badge dot={!!unread} offset={[-5, 5]}>
      <Button type="text" aria-label={unread ? "通知，有未读消息" : "通知"} icon={<BellOutlined />} onClick={() => { setPages([]); setOpen(true); }} />
    </Badge>
    <Drawer title="通知" open={open} onClose={() => { request.current?.abort(); setBusy(undefined); setOpen(false); }} width={440} destroyOnHidden>
      <div className="notification-tools"><Segmented value={filter} onChange={setFilter} options={["全部", "未读", "待办"]} />
        <Button aria-label="刷新通知" icon={<ReloadOutlined />} loading={query.isFetching} onClick={() => void query.refetch()} /></div>
      <p className="muted notification-caption">筛选仅作用于当前页。标为已读后，待办仍会保留。</p>
      {query.isError ? <Alert type="error" showIcon message="通知加载失败" action={<Space>{cursor && <Button onClick={() => setPages([])}>返回首页</Button>}<Button onClick={() => void query.refetch()}>重试</Button></Space>} />
        : !data ? <Skeleton active /> : <>
          {(rows.length === 0) && <Empty description={filter === "未读" ? "暂无未读通知" : "暂无通知"} />}
          <ul className="workspace-notices">{rows.map(item => <li key={item.key} className={item.read ? "notice-read" : ""}>
            <div><Tag color={item.read ? undefined : "blue"}>{labels[item.kind]}</Tag>{!item.read && <span className="notice-dot" aria-label="未读" />}</div>
            <strong>{item.title}</strong><p>{item.detail}</p>
            <Space><Button size="small" loading={busy === item.key} disabled={busy !== undefined && busy !== item.key} onClick={() => void openItem(item)}>查看</Button>
              {!item.read && <Button size="small" type="text" disabled={busy !== undefined} onClick={async () => { setBusy(item.key); try { await mark(item); } catch (e) { message.error((e as Error).message); } finally { setBusy(undefined); } }}>标为已读</Button>}</Space>
          </li>)}</ul>
          {(cursor || data.nextCursor) && <Space>
            <Button disabled={!cursor || !!busy} onClick={() => setPages(pages.slice(0, -1))}>上一页</Button>
            第 {pages.length + 1} 页
            <Button disabled={!data.nextCursor || !!busy} onClick={() => data.nextCursor && setPages([...pages, data.nextCursor])}>下一页</Button>
          </Space>}
        </>}
    </Drawer>
  </>;
}

export function WorkspaceDashboard({ libraries, navigate, read, openLibrary, openAccessRequests }: {
  openAccessRequests?: OpenAccessRequests; libraries: Library[]; navigate: (page: string) => void; read: (id: number, revision?: number) => void; openLibrary: (id: number) => void;
}) {
  const query = useSignals();
  const data = query.isError ? undefined : query.data;
  return <section className="workspace-dashboard" aria-label="工作台概览">
    {query.isError && <Alert type="error" showIcon message="待办概览加载失败" action={<Button onClick={() => void query.refetch()}>重试</Button>} />}
    <div className="workspace-metrics">
      {[
        { label: "待我审核", value: data ? `${data.incoming}${data.incomingMore ? "+" : ""}` : "—", page: "reviews" },
        (data?.accessRequests ?? 0) > 0
          ? { label: "访问审批", value: `${data!.accessRequests}${data!.accessRequestsMore ? "+" : ""}`, page: "accessRequests" }
          : { label: "最近退回", value: data ? `${data.returned}${data.submissionsMore ? "+" : ""}` : "—", page: "reviewsMine" },
        { label: "有效期待办", value: data?.governance ?? "—", page: "governance" },
        { label: "可访问知识库", value: libraries.length, page: "libraries" },
      ].map(item => <button className="workspace-metric" key={item.label} onClick={() => item.page === "accessRequests" ? void openAccessRequests?.("incoming") : navigate(item.page)}><span>{item.label}</span><strong>{item.value}</strong><ArrowRightOutlined aria-hidden /></button>)}
    </div>
    <div className="workspace-columns">
      <section className="workspace-panel"><div className="section-heading"><h2>需要处理</h2><Button type="link" onClick={() => (data?.accessRequests ?? 0) > 0 ? void openAccessRequests?.("incoming") : navigate("reviews")}>{(data?.accessRequests ?? 0) > 0 ? "访问审批" : "审核中心"}</Button></div>
        {!data && !query.isError ? <Skeleton active /> : !data || data.items.filter(i => i.documentId !== null || i.kind === "ACCESS_REQUEST").length === 0 ? <Empty description="当前没有待处理事项" image={Empty.PRESENTED_IMAGE_SIMPLE} /> : <ul className="dashboard-todos">{data.items.filter(i => i.documentId !== null || i.kind === "ACCESS_REQUEST").slice(0, 8).map(item => <li key={item.key}><div><Tag>{labels[item.kind]}</Tag><strong title={item.title}>{item.title}</strong><p>{item.detail}</p></div><Button onClick={() => item.kind === "ACCESS_REQUEST" ? void openAccessRequests?.("incoming", item.libraryId ?? undefined, item.accessRequestId ?? undefined) : read(item.documentId!, item.revision ?? 0)}>处理</Button></li>)}</ul>}
        {data && <small className="muted">审核及退回统计覆盖最近一页，超过时以“+”提示。更新于 {new Date(data.asOf).toLocaleTimeString()}</small>}
      </section>
      <section className="workspace-panel"><div className="section-heading"><h2>知识库</h2><Button type="link" onClick={() => navigate("libraries")}>全部</Button></div>
        {libraries.length === 0 ? <Empty description="暂无可访问知识库" image={Empty.PRESENTED_IMAGE_SIMPLE} /> : <ul className="dashboard-libraries">{libraries.slice(0, 6).map(l => <li key={l.id}><button onClick={() => openLibrary(l.id)}><strong>{l.name}</strong><span>{l.description || "查看资料"}</span></button></li>)}</ul>}
        <Button block onClick={() => navigate("search")}>搜索资料</Button>
      </section>
    </div>
  </section>;
}
