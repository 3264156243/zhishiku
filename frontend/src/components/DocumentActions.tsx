import DocumentVersions from "./DocumentVersions";
import RetentionHold from "./RetentionHold";
import { DocumentClassification } from "./Classification";
import { useState } from "react";
import {
  App,
  Alert,
  Button,
  Modal,
  Popconfirm,
  Select,
  Space,
  Switch,
  Tooltip,
} from "antd";
import { api, downloadDocument, json } from "../api";
import type { Document, Library, Member } from "../api";
import { hasPermission } from "../permissions";
interface Access {
  restricted: boolean;
  userIds: number[];
  version: number;
}
export default function DocumentActions({
  document,
  reviewRevision,
  library,
  userId,
  showDownload = true,
  onChanged,
  onDeleted,
}: {
  document: Document;
  reviewRevision?: number;
  library?: Library;
  userId: number;
  showDownload?: boolean;
  onChanged: () => Promise<void>;
  onDeleted: () => void;
}) {
  const { message } = App.useApp();
  const [access, setAccess] = useState<Access>();
  const [members, setMembers] = useState<Member[]>([]);
  const [busy, setBusy] = useState(false);
  const canManage = hasPermission(library, "MANAGE");
  const canEdit = hasPermission(library, "EDIT");
  const canDownload = hasPermission(library, "DOWNLOAD");
  const writable = library?.state === "ACTIVE";
  const canDelete =
    writable &&
    (canManage ||
      (document.authorId === userId &&
        document.status === "DRAFT" &&
        canEdit));
  async function editAccess() {
    try {
      const [settings, people] = await Promise.all([
        api<Access>(`/documents/${document.id}/access`),
        api<Member[]>(`/libraries/${document.libraryId}/members`),
      ]);
      setMembers(people.filter((person) => person.enabled));
      setAccess(settings);
    } catch (error) {
      message.error((error as Error).message);
    }
  }
  return (
    <>
      <Space wrap>
        {canManage && <RetentionHold documentId={document.id} onChanged={onChanged} />}
        {showDownload && <Tooltip
          title={
            canDownload ? undefined : "请向知识库负责人申请下载权限"
          }
        >
          <Button
            disabled={!canDownload}
            onClick={async () => {
              try {
                await downloadDocument(document.id, document.filename);
                message.success("已开始下载");
              } catch (error) {
                message.error((error as Error).message);
              }
            }}
          >
            下载原文件
          </Button>
        </Tooltip>}
        {canManage && <Button onClick={editAccess}>文档权限</Button>}
        {writable && canEdit && (
          <DocumentClassification
            documentId={document.id}
            libraryId={document.libraryId}
            onChanged={onChanged}
          />
        )}
        <DocumentVersions
          key={document.id}
          document={document}
          reviewRevision={reviewRevision}
          library={library}
          userId={userId}
          onChanged={onChanged}
        />
        {canDelete && (
          <Popconfirm
            title="将这份资料移入回收站？"
            onConfirm={async () => {
              try {
                await api(
                  `/documents/${document.id}?version=${document.version}`,
                  { method: "DELETE" },
                );
                onDeleted();
                message.success("资料已移入回收站");
              } catch (error) {
                message.error((error as Error).message);
              }
            }}
          >
            <Button danger>移入回收站</Button>
          </Popconfirm>
        )}
      </Space>
      <Modal
        title="文档访问范围"
        open={!!access}
        onCancel={() => setAccess(undefined)}
        okText="保存文档权限"
        confirmLoading={busy}
        onOk={async () => {
          if (!access) return;
          setBusy(true);
          try {
            await api(`/documents/${document.id}/access`, json("PUT", access));
            setAccess(undefined);
            await onChanged();
            message.success("文档权限已保存");
          } catch (error) {
            message.error((error as Error).message);
          } finally {
            setBusy(false);
          }
        }}
        destroyOnHidden
      >
        <div className="toolbar">
          <span>仅指定成员可访问</span>
          <Switch
            aria-label="仅指定成员可访问"
            checked={access?.restricted}
            onChange={(restricted) =>
              setAccess((current) => current && { ...current, restricted })
            }
          />
        </div>
        {access?.restricted ? (
          <>
            <Select
              aria-label="可访问成员"
              mode="multiple"
              style={{ width: "100%" }}
              placeholder="选择可访问的库成员"
              value={access.userIds}
              onChange={(userIds) => setAccess({ ...access, userIds })}
              options={members.map((member) => ({
                value: member.userId,
                label: `${member.displayName} / ${member.username}`,
              }))}
            />
            {!access.userIds.includes(userId) && (
              <Alert
                type="warning"
                showIcon
                message="保存后你将无法阅读这份资料，请确认指定成员包含正确的接收人。"
                style={{ marginTop: 16 }}
              />
            )}
          </>
        ) : (
          <Alert
            type="info"
            message="遵循知识库成员权限，草稿和待审核资料继续受发布状态限制。"
          />
        )}
      </Modal>
    </>
  );
}
