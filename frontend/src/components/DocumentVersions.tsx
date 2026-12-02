import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Input,
  Modal,
  Popconfirm,
  Select,
  Space,
  Table,
  Tag,
  Upload,
} from "antd";
import { api, downloadDocument, json } from "../api";
import type { Document, Library } from "../api";
import { parseStates } from "../labels";
import { hasPermission } from "../permissions";
import RevisionComparison from "./RevisionComparison";
import RevisionRetention from "./RevisionRetention";
import RevisionReader from "./RevisionReader";
import { EditLease, useEditLease } from "./EditLease";

import { ReviewGuidance, ReviewReject } from "./ReviewControls";
import { ReviewSubmit, ReviewDecision, ReviewProcess } from "./ReviewWorkflow";
import ReviewReminder from "./ReviewReminder";

interface Revision {
  number: number;
  creatorId: number;
  creatorName: string;
  filename: string;
  byteSize: number;
  state: string;
  version: number;
  changeNote: string;
  createdAt: string;
  current: boolean;
  parseState: string;
  taskId?: number;
  taskVersion?: number;
  errorMessage?: string;
}
interface Preview {
  number: number;
  filename: string;
  content: string;
  state: string;
}
const states: Record<string, string> = {
  DRAFT: "修订草稿",
  PENDING: "待审核",
  PUBLISHED: "已发布",
  CANCELLED: "已撤销",
};

export default function DocumentVersions({
  document,
  reviewRevision,
  library,
  userId,
  onChanged,
}: {
  document: Document;
  reviewRevision?: number;
  library?: Library;
  userId: number;
  onChanged: () => Promise<void>;
}) {
  const { message, modal } = App.useApp();
  const [open, setOpen] = useState(!!reviewRevision);
  const [focused, setFocused] = useState(reviewRevision);
  const [busy, setBusy] = useState(false);
  const [actionError, setActionError] = useState("");
  const [note, setNote] = useState("");
  const [preview, setPreview] = useState<Preview[]>([]);
  const [reading, setReading] = useState<number>();
  const [editing, setEditing] = useState<Revision>();
  const [editedNote, setEditedNote] = useState("");
  const [editError, setEditError] = useState("");
  const [compare, setCompare] = useState<number[]>([]);
  const revisions = useQuery({
    queryKey: ["versions", document.id],
    queryFn: ({ signal }) => api<{ documentVersion: number; versions: Revision[] }>(`/documents/${document.id}/versions/snapshot`, { signal }),
    enabled: open,
    refetchInterval: open ? 2000 : false,
    gcTime: 0,
  });
  const active = library?.state === "ACTIVE";
  const writable = active && hasPermission(library, "EDIT");
  const canReview = active && hasPermission(library, "REVIEW");
  const canManage = active && hasPermission(library, "MANAGE");
  const libraryAllowsDirectPublish = !document.noteSubmission && library?.publishMode === "DIRECT_PUBLISH";
  const canPublish = writable && hasPermission(library, "PUBLISH") && libraryAllowsDirectPublish;
  const leaseEnabled = open && writable && document.status === "PUBLISHED" && document.parseState === "READY";
  const lease = useEditLease(document.id, leaseEnabled);
  const draftDirty = note.length > 0 || (!!editing && editedNote !== editing.changeNote);
  useEffect(() => {
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "revision", dirty: draftDirty } }));
    const leave = (event: BeforeUnloadEvent) => { if (draftDirty) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", leave);
    return () => {
      window.removeEventListener("beforeunload", leave);
      window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "revision", dirty: false } }));
    };
  }, [document.id, draftDirty]);
  function closeVersions() {
    if (busy) return;
    const close = () => { setNote(""); setEditing(undefined); setEditedNote(""); setOpen(false); };
    if (draftDirty) modal.confirm({ title: "放弃未保存的修订说明并结束编辑？", okText: "放弃并关闭", cancelText: "继续编辑", onOk: close });
    else close();
  }
  function closeNote() {
    if (busy) return;
    if (editing && editedNote !== editing.changeNote) modal.confirm({ title: "放弃未保存的修订说明？", okText: "放弃修改", cancelText: "继续编辑", onOk: () => setEditing(undefined) });
    else setEditing(undefined);
  }
  const pending = revisions.data?.versions.some((item) =>
    ["DRAFT", "PENDING"].includes(item.state),
  );
  const ownRevision = revisions.isError ? undefined : revisions.data?.versions.find((item) =>
    item.creatorId === userId && item.parseState === "READY"
      && ["DRAFT", "PENDING"].includes(item.state),
  );
  async function run(action: () => Promise<unknown>, success: string) {
    setBusy(true);
    setActionError("");
    try {
      await action();
      await onChanged();
      await revisions.refetch();
      message.success(success);
      return true;
    } catch (failure) {
      setActionError((failure as Error).message);
      // Refresh both displays after a conflict or uncertain response, without replaying a write.
      try { await onChanged(); await revisions.refetch(); } catch { /* Keep the original failure visible. */ }
      return false;
    } finally {
      setBusy(false);
    }
  }
  async function transition(revision: Revision, action: string, reason?: string, reviewerId?: number) {
    return run(
      () =>
        api(
          `/documents/${document.id}/versions/${revision.number}/transition`,
          json("POST", { version: revision.version, action, reason, reviewerId }),
        ),
      action === "approve" || action === "publish"
        ? "修订已发布"
        : action === "submit"
          ? "修订已送审"
          : action === "reject"
            ? "修订已退回"
            : "修订已撤销",
    );
  }
  async function show(numbers: number[]) {
    if (numbers.length === 1) { setReading(numbers[0]); return; }
    try {
      setPreview(
        await Promise.all(
          numbers.map((number) =>
            api<Preview>(`/documents/${document.id}/versions/${number}`),
          ),
        ),
      );
    } catch (failure) {
      message.error((failure as Error).message);
    }
  }
  return (
    <>
      <Button onClick={() => { setFocused(undefined); setOpen(true); }}>内容版本</Button>
      <Modal
        title={focused ? `审阅修订 V${focused}` : "内容版本"}
        open={open}
        onCancel={closeVersions}
        maskClosable={!draftDirty && !busy}
        footer={null}
        width={1000}
        destroyOnHidden
      >
        <Alert
          showIcon
          type="info"
          className="content-alert"
          message={libraryAllowsDirectPublish
            ? "当前发布内容持续可用。有编辑和发布权限的修订作者可直接发布，也可提交给另一位审核者审核。历史版本继续使用当前文档访问范围。"
            : "当前发布内容持续可用，新修订须由另一位审核者批准后生效。历史版本继续使用当前文档访问范围。"}
          description="支持TXT、MD、PDF、DOCX、XLSX、PPTX、PNG/JPG修订。复杂格式先解析，完成后可送审；失败可重试或撤销，旧发布内容持续可用。"
        />
        {revisions.isError && (
          <Alert type="error" message={(revisions.error as Error).message} />
        )}
        {actionError && <Alert className="content-alert" type="error" showIcon message={actionError}
          description="请核对版本和编辑占用后再操作。" closable onClose={() => setActionError("")} />}
        {open && ownRevision && (!focused || ownRevision.number === focused) && (
          <ReviewGuidance id={document.id} revision={ownRevision.number} pending={ownRevision.state === "PENDING"} />
        )}
        {focused && <Button onClick={() => setFocused(undefined)}>查看全部版本</Button>}
        {leaseEnabled && <EditLease lease={lease} disabled={busy} dirty={draftDirty} />}
        {writable && document.status === "PUBLISHED" && (
          <Space wrap className="reader-actions">
            <Input
              aria-label="修订说明"
              placeholder="说明本次修改"
              maxLength={500}
              value={note}
              disabled={busy || !lease.canWrite || revisions.isError || !revisions.data}
              onChange={(event) => setNote(event.target.value)}
              style={{ maxWidth: 280 }}
            />
            <Upload
              accept=".txt,.md,.pdf,.docx,.xlsx,.pptx,.png,.jpg,.jpeg"
              showUploadList={false}
              disabled={busy || pending || !lease.canWrite || revisions.isError || !revisions.data}
              beforeUpload={(file) => {
                const body = new FormData();
                body.append("file", file);
                body.append("currentVersion", String(revisions.data!.documentVersion));
                body.append("note", note);
                void run(
                  () =>
                    api(`/documents/${document.id}/versions`, {
                      method: "POST",
                      body,
                      headers: lease.headers(),
                    }),
                  "已创建修订草稿",
                ).then(success => { if (success) setNote(""); });
                return false;
              }}
            >
              <Button disabled={busy || pending || !lease.canWrite || revisions.isError || !revisions.data}>上传文件修订</Button>
            </Upload>
          </Space>
        )}
        {canManage &&
          document.status === "PUBLISHED" && (
            <RevisionRetention
              key={document.id}
              documentId={document.id}
              onChanged={async () => {
                await onChanged();
                await revisions.refetch();
              }}
            />
          )}
        <Space wrap className="reader-actions">
          <Select
            mode="multiple"
            aria-label="对照版本"
            placeholder="选择两个版本对照"
            maxCount={2}
            value={compare}
            style={{ minWidth: 230 }}
            onChange={setCompare}
            options={(revisions.data?.versions ?? [])
              .filter((item) => item.parseState === "READY")
              .map((item) => ({
                value: item.number,
                label: `V${item.number} · ${states[item.state]}`,
              }))}
          />
          <Button
            disabled={compare.length !== 2}
            onClick={() => void show(compare)}
          >
            对照查看
          </Button>
        </Space>
        <Table<Revision>
          rowKey="number"
          loading={revisions.isLoading}
          dataSource={revisions.isError ? undefined : revisions.data?.versions.filter((item) => !focused || item.number === focused)}
          scroll={{ x: 800 }}
          columns={[
            {
              title: "内容版本",
              render: (_, item) => (
                <Space>
                  <Button
                    type="link"
                    disabled={item.parseState !== "READY"}
                    onClick={() => void show([item.number])}
                  >
                    V{item.number}
                  </Button>
                  {item.current && <Tag color="green">当前</Tag>}
                </Space>
              ),
            },
            {
              title: "状态",
              dataIndex: "state",
              render: (state) => <Tag>{states[state] ?? state}</Tag>,
            },
            {
              title: "文档处理",
              render: (_, item) => (
                <>
                  <Tag color={item.parseState === "FAILED" ? "red" : "default"}>
                    {parseStates[item.parseState]}
                  </Tag>
                  {item.errorMessage && (
                    <div className="muted">{item.errorMessage}</div>
                  )}
                </>
              ),
            },
            { title: "提交人", dataIndex: "creatorName" },
            {
              title: "修订说明",
              dataIndex: "changeNote",
              render: (value) => value || "—",
            },
            {
              title: "创建时间",
              dataIndex: "createdAt",
              render: (value) => new Date(value).toLocaleString("zh-CN"),
            },
            {
              title: "操作",
              render: (_, item) => (
                <Space wrap>
                  {item.state === "PENDING" && canManage && item.creatorId !== userId && <ReviewReminder id={document.id} revision={item.number} />}
                  {writable &&
                    item.state === "DRAFT" &&
                    item.creatorId === userId && (
                      <Button
                        size="small"
                        disabled={busy || !lease.canWrite}
                        onClick={() => {
                          setEditing(item);
                          setEditedNote(item.changeNote);
                          setEditError("");
                        }}
                      >
                        编辑说明
                      </Button>
                    )}
                  {writable &&
                    item.state === "DRAFT" &&
                    item.taskId &&
                    ["FAILED", "CANCELLED"].includes(item.parseState) &&
                    (item.creatorId === userId || canReview || canManage) && (
                      <Button
                        size="small"
                        loading={busy}
                        onClick={() =>
                          void run(
                            () =>
                              api(
                                `/tasks/${item.taskId}/retry`,
                                json("POST", { version: item.taskVersion }),
                              ),
                            "修订已重新排队",
                          )
                        }
                      >
                        重试解析
                      </Button>
                    )}
                  <Button
                    size="small"
                    disabled={!hasPermission(library, "DOWNLOAD")}
                    onClick={async () => {
                      try {
                        await downloadDocument(
                          document.id,
                          item.filename,
                          item.number,
                        );
                      } catch (failure) {
                        message.error((failure as Error).message);
                      }
                    }}
                  >
                    下载此版本
                  </Button>
                  {writable &&
                    item.parseState === "READY" &&
                    item.state === "DRAFT" &&
                    item.creatorId === userId && (
                      <ReviewSubmit id={document.id} revision={item.number} label="修订送审" busy={busy} submit={reviewer => transition(item,"submit",undefined,reviewer)} />
                    )}
                  {canPublish &&
                    item.parseState === "READY" &&
                    item.state === "DRAFT" &&
                    item.creatorId === userId && (
                      <Popconfirm
                        title="直接发布此修订？"
                        description="发布后将替换当前可检索的资料内容。"
                        onConfirm={async () => { await transition(item, "publish"); }}
                      >
                        <Button size="small" type="primary" loading={busy}>直接发布</Button>
                      </Popconfirm>
                    )}
                  {active &&
                    item.state === "PENDING" &&
                    item.parseState === "READY" &&
                    item.creatorId !== userId &&
                    canReview && (
                      <>
                        <ReviewDecision id={document.id} revision={item.number} busy={busy} decide={(action,reason) => transition(item,action,reason)} />
                      </>
                    )}
                  {active &&
                    ["DRAFT", "PENDING"].includes(item.state) &&
                    ((item.creatorId === userId && writable) || canManage) && (
                      <Popconfirm
                        title="撤销此未发布修订？"
                        onConfirm={async () => { await transition(item, "cancel"); }}
                      >
                        <Button size="small">撤销修订</Button>
                      </Popconfirm>
                    )}
                  {["DRAFT","PENDING"].includes(item.state) && (item.creatorId===userId || canReview || canManage) && <ReviewProcess id={document.id} revision={item.number} onChanged={onChanged} />}
                  {writable &&
                    !pending &&
                    !item.current &&
                    item.state === "PUBLISHED" && (
                      <Popconfirm
                        title={`从V${item.number}创建恢复草稿？`}
                        onConfirm={() =>
                          run(
                            () =>
                              api(
                                `/documents/${document.id}/versions/${item.number}/restore`,
                                { ...json("POST", {
                                  currentVersion: revisions.data!.documentVersion,
                                }), headers: { ...json("POST", {}).headers, ...lease.headers() } },
                              ),
                            canPublish ? "已创建恢复草稿，可直接发布或送审" : "已创建恢复草稿，请送审后发布",
                          )
                        }
                      >
                        <Button size="small" disabled={busy || !lease.canWrite || revisions.isError || !revisions.data}>恢复为草稿</Button>
                      </Popconfirm>
                    )}
                </Space>
              ),
            },
          ]}
        />
      </Modal>
      <Modal
        title="版本内容对照"
        open={!!preview.length}
        onCancel={() => setPreview([])}
        footer={null}
        width={1100}
        destroyOnHidden
      >
        {preview.length === 2 && (
          <RevisionComparison
            key={preview.map((item) => item.number).join("-")}
            versions={preview}
          />
        )}
      </Modal>
      <Modal title={`版本原件 · V${reading ?? ""}`} open={reading !== undefined}
        onCancel={() => setReading(undefined)} footer={null} width="min(1280px, calc(100vw - 24px))"
        styles={{ body: { paddingTop: 8 } }} destroyOnHidden>
        {reading !== undefined && <RevisionReader documentId={document.id} number={reading}
          canDownload={hasPermission(library, "DOWNLOAD")} />}
      </Modal>
      <Modal
        title="编辑修订说明"
        open={!!editing}
        confirmLoading={busy}
        okText="保存说明"
        onCancel={closeNote}
        maskClosable={!draftDirty && !busy}
        okButtonProps={{ disabled: !lease.canWrite || busy }}
        onOk={async () => {
          if (!editing) return;
          setBusy(true);
          setEditError("");
          try {
            await api(
              `/documents/${document.id}/versions/${editing.number}/note`,
              { ...json("PUT", { version: editing.version, note: editedNote }), headers: { ...json("PUT", {}).headers, ...lease.headers() } },
            );
            await onChanged();
            await revisions.refetch();
            setEditing(undefined);
            message.success("修订说明已保存");
          } catch (failure) {
            setEditError((failure as Error).message);
          } finally {
            setBusy(false);
          }
        }}
      >
        <Input.TextArea
          aria-label="修订说明内容"
          maxLength={500}
          showCount
          rows={4}
          value={editedNote}
          disabled={busy}
          onChange={(event) => setEditedNote(event.target.value)}
        />
        {!lease.canWrite && <>
          <Alert className="content-alert" type="warning" showIcon message="当前没有有效编辑占用，说明草稿已保留。恢复编辑占用后可继续保存。" />
          {leaseEnabled && <EditLease lease={lease} disabled={busy} dirty={draftDirty} />}
        </>}
        {editError && (
          <Alert
            type="error"
            message={editError}
            action={
              <Button
                onClick={async () => {
                  const fresh = await revisions.refetch();
                  const latest = fresh.data?.versions.find(
                    (item) => item.number === editing?.number,
                  );
                  if (latest && (editedNote === editing?.changeNote || await new Promise<boolean>(resolve => modal.confirm({ title: "载入最新说明会覆盖当前草稿，继续？", okText: "载入最新", cancelText: "保留草稿", onOk: () => resolve(true), onCancel: () => resolve(false) })))) {
                    setEditing(latest);
                    setEditedNote(latest.changeNote);
                    setEditError("");
                  }
                }}
              >
                载入最新说明
              </Button>
            }
          />
        )}
      </Modal>
    </>
  );
}
