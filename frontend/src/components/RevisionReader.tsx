import { useQuery } from "@tanstack/react-query";
import { Alert, App, Button, Space, Spin, Tag } from "antd";
import { api, downloadDocument, type Document } from "../api";
import SourceViewer from "./SourceViewer";

export default function RevisionReader({ documentId, number, canDownload }: {
  documentId: number; number: number; canDownload: boolean;
}) {
  const { message } = App.useApp();
  const source = useQuery({
    queryKey: ["revision-source", documentId, number],
    queryFn: ({ signal }) => api<Document>(`/documents/${documentId}/versions/${number}/source`, { signal }),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  if (source.isError) return <Alert type="error" showIcon message="此版本暂不可用，内容已隐藏"
    description={source.error.message} action={<Button onClick={() => void source.refetch()}>重新核对</Button>} />;
  if (!source.isFetchedAfterMount || !source.data) return <Spin aria-label="正在核对历史版本" />;
  const document = source.data;
  return <>
    <Space wrap>
      <span>{document.filename}</span>
      <Tag>内容版本 V{number}</Tag>
      <Tag>{document.status === "PUBLISHED" ? "已发布" : document.status === "PENDING" ? "待审核" : document.status === "CANCELLED" ? "已撤销" : "修订草稿"}</Tag>
      {canDownload && <Button onClick={async () => {
        try { await downloadDocument(documentId, document.filename, number); }
        catch (failure) { message.error((failure as Error).message); }
      }}>下载此原件</Button>}
    </Space>
    <SourceViewer key={`${documentId}:${number}`} document={document} historical />
  </>;
}
