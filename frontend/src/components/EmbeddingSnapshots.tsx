import { useState } from "react";
import { Alert, App, Button, Empty, List, Modal, Space, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";
import type { IndexPublication } from "./EmbeddingPublications";

type Snapshot = Omit<IndexPublication, "id" | "buildId" | "publishedAt" | "current"> & {
  id: string; sourceBuildId: string; createdAt: string;
};
type Preview = {
  snapshot: Snapshot; canRestore: boolean; blockers: string[]; chunkingMatchesCurrent: boolean;
  documentVersion: number; buildId: string | null; token: string;
};

export default function EmbeddingSnapshots({ documentId, active, documentVersion, buildId, canCreate, disabled, refresh }: {
  documentId: number; active: boolean; documentVersion: number; buildId: string | null;
  canCreate: boolean; disabled: boolean; refresh: () => Promise<void>;
}) {
  const { message } = App.useApp();
  const [busy, setBusy] = useState(false);
  const [preview, setPreview] = useState<Preview>();
  const [error, setError] = useState<string>();
  const [deleteTarget, setDeleteTarget] = useState<Snapshot>();
  const path = `/admin/embedding-index/documents/${documentId}/snapshots`;
  const records = useQuery({ queryKey: ["embedding-snapshots", documentId],
    queryFn: ({ signal }) => api<Snapshot[]>(path, { signal }), enabled: active,
    retry: false, refetchInterval: active && !busy && !deleteTarget ? 3000 : false,
  });
  const blocked = busy || disabled || records.isError;
  const visiblePreview = active && !records.isError && records.data?.some(item => item.id === preview?.snapshot.id) ? preview : undefined;
  async function perform(action: "create" | "preview" | "restore" | "delete", snapshot?: Snapshot) {
    if (blocked) return;
    setBusy(true); setError(undefined);
    if (action !== "restore") setPreview(undefined);
    try {
      const revision = { documentVersion, buildId };
      if (action === "create") {
        await api(path, json("POST", revision));
        message.success("当前索引快照已保存，同一代际不会重复保存");
      } else if (action === "delete" && snapshot) {
        await api(`${path}/${snapshot.id}`, json("DELETE", revision));
        setDeleteTarget(undefined);
        message.success("快照已删除，当前索引保持不变");
      } else if (action === "preview" && snapshot) {
        setPreview(await api<Preview>(`${path}/${snapshot.id}/preview`, json("POST", revision)));
      } else if (action === "restore" && visiblePreview) {
        await api(`${path}/${visiblePreview.snapshot.id}/restore`, json("POST", {
          documentVersion: visiblePreview.documentVersion, buildId: visiblePreview.buildId, token: visiblePreview.token,
        }));
        setPreview(undefined); message.success("快照已恢复为新的索引代际");
        await refresh();
      }
      await records.refetch();
    } catch (failure) {
      setPreview(undefined);
      setError(failure instanceof Error ? failure.message : "操作失败，请刷新后重试");
      await refresh();
    } finally { setBusy(false); }
  }
  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    <Typography.Text type="secondary">手动保存完整向量与原文位置，用于恢复同一正文版本的索引。恢复前检查不会修改资料或索引。</Typography.Text>
    <Button onClick={() => void perform("create")} loading={busy} disabled={blocked || !canCreate}>保存当前索引快照</Button>
    {error && <Alert type="error" showIcon message={error} />}
    {records.isError ? <Alert type="error" message="无法读取快照，已隐藏旧记录及恢复操作"
      action={<Button onClick={() => { setPreview(undefined); void records.refetch(); }}>重试</Button>} /> : <>
      <List loading={records.isPending} dataSource={records.data ?? []}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="尚未保存索引快照" /> }}
        renderItem={item => <List.Item key={item.id}>
          <Space direction="vertical" size={4} style={{ width: "100%", overflowWrap: "anywhere" }}>
            <time dateTime={item.createdAt}>{new Date(item.createdAt).toLocaleString()}</time>
            <Typography.Text type="secondary">正文 V{item.contentRevision} · {item.indexedChunks} 段 · {item.model} · {item.dimensions} 维</Typography.Text>
            <Space wrap>
              <Button size="small" disabled={blocked} onClick={() => void perform("preview", item)}>恢复前检查</Button>
              <Button size="small" danger disabled={blocked} onClick={() => setDeleteTarget(item)}>删除快照</Button>
            </Space>
          </Space>
        </List.Item>} />
      {visiblePreview && <Space direction="vertical" size="small" style={{ width: "100%" }}>
        <Alert showIcon type={visiblePreview.canRestore ? "info" : "warning"}
          message={visiblePreview.canRestore ? "检查通过，请确认恢复" : "此快照当前无法恢复"}
          description={visiblePreview.canRestore
            ? `将恢复 ${new Date(visiblePreview.snapshot.createdAt).toLocaleString()} 保存的索引，并取消此资料尚未完成的索引任务。原文件与权限保持不变，恢复过程不调用模型。`
            : visiblePreview.blockers.join("；")} />
        {!visiblePreview.chunkingMatchesCurrent && <Typography.Text type="secondary">此快照采用的切分策略与当前配置不同。恢复保留快照策略；需要新策略时请重新建立索引。</Typography.Text>}
        <Space wrap>
          {visiblePreview.canRestore && <Button type="primary" disabled={blocked} onClick={() => void perform("restore")}>确认恢复索引</Button>}
          <Button disabled={busy} onClick={() => setPreview(undefined)}>取消检查</Button>
        </Space>
      </Space>}
    </>}
    <Modal title="永久删除此快照？" open={active && !records.isError && deleteTarget != null}
      okText="删除快照" cancelText="取消" confirmLoading={busy} okButtonProps={{ danger: true, disabled: blocked }}
      cancelButtonProps={{ disabled: busy }} closable={!busy} maskClosable={!busy}
      onCancel={() => setDeleteTarget(undefined)} onOk={() => perform("delete", deleteTarget)}>
      <p>删除后无法用此快照恢复。当前索引和原文件保留。</p>
      {deleteTarget && <time dateTime={deleteTarget.createdAt}>{new Date(deleteTarget.createdAt).toLocaleString()}</time>}
    </Modal>
    <Typography.Text type="secondary">每份资料最多手动保存10份快照，不自动创建或清理。冻结资料禁止删除快照；快照沿用当前资料访问权限，永久删除资料时一并销毁。</Typography.Text>
  </Space>;
}
