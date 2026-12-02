import { useState } from "react";
import { Alert, Button, Empty, List, Space, Tag, Typography } from "antd";
import { useQuery } from "@tanstack/react-query";
import { api } from "../api";

export type IndexPublication = {
  id: number;
  buildId: string;
  documentVersion: number;
  contentRevision: number;
  model: string;
  dimensions: number;
  indexedChunks: number;
  chunking: { algorithm: string; maxCodePoints: number; minimumBoundaryCodePoints: number };
  publishedAt: string;
  current: boolean;
};
type PublicationPage = { items: IndexPublication[]; nextBefore: number | null };

export default function EmbeddingPublications({ documentId, active, buildId, publication, matchesCurrent }: {
  documentId: number;
  active: boolean;
  buildId: string | null;
  publication: IndexPublication | null;
  matchesCurrent: boolean | null;
}) {
  const [before, setBefore] = useState<number>();
  const records = useQuery({
    queryKey: ["embedding-publications", documentId, before],
    queryFn: ({ signal }) => api<PublicationPage>(`/admin/embedding-index/documents/${documentId}/publications${before == null ? "" : `?before=${before}`}`, { signal }),
    enabled: active,
    retry: false,
    refetchInterval: active ? 3000 : false,
  });
  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    {buildId && !publication && <Alert type="info" showIcon message="此索引未记录构建策略"
      description="重建成功后可查看实际发布信息。索引是否可用仍取决于当前资料状态和权限。" />}
    {matchesCurrent === false && <Alert type="info" showIcon message="当前切分配置与已发布索引不同"
      description="需要应用当前配置时，请返回上方重建索引。" />}
    {publication && <Typography.Text type="secondary">当前索引发布于 {new Date(publication.publishedAt).toLocaleString()}，正文 V{publication.contentRevision}。</Typography.Text>}
    {records.isError ? <Alert type="error" message="无法读取发布记录，已隐藏旧记录"
      action={<Button onClick={() => void records.refetch()}>重试</Button>} /> : <>
      <List loading={records.isPending} dataSource={records.data?.items ?? []}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无发布记录，成功建立索引后会自动记录" /> }}
        renderItem={item => <List.Item key={item.id}>
          <List.Item.Meta title={<Space wrap>
            <time dateTime={item.publishedAt}>{new Date(item.publishedAt).toLocaleString()}</time>
            {item.current && item.buildId === buildId && <Tag color="green">当前索引</Tag>}
          </Space>} description={<Space direction="vertical" size={2} style={{ overflowWrap: "anywhere" }}>
            <span>正文 V{item.contentRevision} · {item.indexedChunks} 段 · {item.dimensions} 维</span>
            <span>{item.model} · 每段最多 {item.chunking.maxCodePoints} 个字符</span>
            <details><summary>技术信息</summary>
              <div>切分版本：{item.chunking.algorithm}</div>
              <div>构建编号：{item.buildId}</div>
              <div>发布时资料版本：{item.documentVersion}</div>
            </details>
          </Space>} />
        </List.Item>} />
      <Space wrap>
        {before != null && <Button disabled={records.isFetching} onClick={() => setBefore(undefined)}>返回最新记录</Button>}
        {records.data?.nextBefore != null && <Button disabled={records.isFetching} onClick={() => setBefore(records.data!.nextBefore!)}>查看更早记录</Button>}
      </Space>
    </>}
    <Typography.Text type="secondary">每页最多20条，仅记录成功发布。移除索引后保留记录，永久删除资料时一并清理。记录不含历史向量，不能用于回滚。</Typography.Text>
  </Space>;
}
