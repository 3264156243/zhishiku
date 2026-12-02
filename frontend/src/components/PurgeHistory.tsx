import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Modal, Table, Tag } from "antd";
import { api } from "../api";
import type { PurgeReceipt } from "./DocumentPurge";

export default function PurgeHistory({ libraryId, onReceipt }: { libraryId: number; onReceipt: (id: number) => void }) {
  const [open, setOpen] = useState(false), [opening, setOpening] = useState(0), [cursors, setCursors] = useState<number[]>([]);
  const before = cursors.at(-1);
  const history = useQuery({ queryKey: ["purge-history", libraryId, opening, before],
    queryFn: ({ signal }) => api<{ items: PurgeReceipt[]; nextBefore: number | null }>(`/libraries/${libraryId}/purges${before ? `?before=${before}` : ""}`, { signal }),
    enabled: open, refetchInterval: open ? 5000 : false, retry: false, gcTime: 0 });
  return <><Button onClick={() => { setCursors([]); setOpening(value => value + 1); setOpen(true); }}>销毁记录</Button>
    <Modal title="销毁记录" open={open} onCancel={() => setOpen(false)} footer={null} width={960} destroyOnHidden>
      {history.isError && <Alert type="error" message="销毁记录暂不可用，信息已隐藏" description={history.error.message} />}
      <Table rowKey="documentId" dataSource={history.isError ? undefined : history.data?.items} loading={history.isLoading} pagination={false} scroll={{ x: 700 }} columns={[
        { title: "资料编号", dataIndex: "documentId" }, { title: "执行人", dataIndex: "actorName" },
        { title: "销毁时间", dataIndex: "erasedAt", render: v => new Date(v).toLocaleString("zh-CN") },
        { title: "逻辑容量", dataIndex: "logicalBytes", render: v => `${v} 字节` },
        { title: "原件清理", render: (_, r) => <Tag color={r.pendingObjects ? "orange" : "green"}>{r.completedObjects}/{r.objects} 项</Tag> },
        { title: "操作", render: (_, r) => <Button type="link" onClick={() => onReceipt(r.documentId)}>查看回执</Button> },
      ]} />
      <Button disabled={!cursors.length} onClick={() => setCursors(value => value.slice(0, -1))}>上一页</Button>
      <Button disabled={!history.data?.nextBefore || history.isError} onClick={() => setCursors(value => [...value, history.data!.nextBefore!])}>下一页</Button>
    </Modal></>;
}
