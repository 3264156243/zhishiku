import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Drawer, Spin } from "antd";
import { FileTextOutlined } from "@ant-design/icons";
import { api, type CitationLocation, type Document } from "../api";
import SourceViewer from "./SourceViewer";
import { parseTextSegments } from "../reading/ExtractedText";
import "./ConversationCitation.css";

type Citation = { document: Document; location: CitationLocation | null };

export function CitationReader({
  conversation,
  turn,
  index,
  fileLookup = false,
}: {
  conversation: number;
  turn: number;
  index: number;
  canDownload: boolean;
  fileLookup?: boolean;
}) {
  const source = useQuery({
    queryKey: ["conversation-citation", conversation, turn, index],
    queryFn: ({ signal }) =>
      api<Citation>(
        `/conversations/${conversation}/turns/${turn}/citations/${index}`,
        { signal },
      ),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  if (source.isError) {
    return (
      <Alert
        type="error"
        showIcon
        message="引用原文暂不可用，内容已隐藏"
        description={source.error.message}
        action={<Button onClick={() => void source.refetch()}>重试引用</Button>}
      />
    );
  }
  if (!source.isFetchedAfterMount || !source.data)
    return <Spin aria-label="正在核对引用" />;
  const { document, location } = source.data;
  if (location && location.contentRevision !== document.contentRevision)
    return <Alert type="error" message="引用正文版本已变化，请重新打开核对。" />;
  const segments = parseTextSegments(document.locationsJson);
  const body = location?.kind === "SEGMENT" ? segments[location.segmentIndex ?? -1]?.text : document.content;
  const quote = location && body ? body.slice(location.start, location.end) : undefined;
  return (
    <div className="citation-reader">
      <header>
        <h2>{document.title}</h2>
        <p>
          {document.filename} · 内容版本 V{document.contentRevision}
        </p>
      </header>
      {location ? (
        <Alert type="info" showIcon message={`已定位到${location.label}`} />
      ) : !fileLookup && (
        <Alert
          type="warning"
          showIcon
          message="该引用未采集正文定位，请在原文中核对"
        />
      )}
      <SourceViewer
        key={`${document.id}:${document.version}`}
        document={document}
        mode="workspace"
        citation={location ?? undefined}
        initialPage={location?.page ?? undefined}
        annotation={location && quote ? { quote, contentRevision: location.contentRevision, page: location.page ?? undefined, requestId: 0 } : undefined}
      />
    </div>
  );
}

export function ConversationCitation({
  conversation,
  turn,
  index,
  title,
  location,
  canDownload,
  fileLookup = false,
}: {
  conversation: number;
  turn: number;
  index: number;
  title: string;
  location: CitationLocation | null;
  canDownload: boolean;
  fileLookup?: boolean;
}) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button type="link" icon={fileLookup ? <FileTextOutlined aria-hidden /> : undefined} onClick={() => setOpen(true)}>
        {title}
      </Button>
      <span>
        {location
          ? `${location.label} · 内容版本 V${location.contentRevision} · 点击定位原文`
          : "未采集正文位置 · 点击核对原文"}
      </span>
      <Drawer
        title="引用原文"
        open={open}
        onClose={() => setOpen(false)}
        width="min(760px, 100vw)"
        destroyOnHidden
      >
        {open && (
          <CitationReader
            conversation={conversation}
            turn={turn}
            index={index}
            canDownload={canDownload}
            fileLookup={fileLookup}
          />
        )}
      </Drawer>
    </>
  );
}
