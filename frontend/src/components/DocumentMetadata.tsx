import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Checkbox,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Tag,
} from "antd";
import { api, ApiError, json } from "../api";
import type { Document, Library } from "../api";
import "./DocumentMetadata.css";
import MetadataHistory from "./MetadataHistory";
import { EditLease, useEditLease } from "./EditLease";
import { securityLevels } from "../securityLevels";
import type { SecurityLevel } from "../securityLevels";

export interface Metadata {
  documentId: number;
  title: string;
  source: string;
  attribution: string;
  effectiveFrom: string | null;
  expiresAt: string | null;
  replacementDocumentId: number | null;
  replacementTitle: string | null;
  replacementRestricted: boolean;
  updatedAt: string;
  version: number;
  validityState: string;
  canEdit: boolean;
  canManageValidity: boolean;
  canViewHistory: boolean;
  securityLevel: SecurityLevel | null;
}
const states: Record<string, string> = {
  ACTIVE: "生效中",
  NOT_YET_EFFECTIVE: "未生效",
  EXPIRED: "已过期",
  SUPERSEDED: "已替代",
};
function localTime(instant: string | null) {
  if (!instant) return "";
  const value = new Date(instant);
  if (Number.isNaN(value.getTime())) return "";
  const pad = (part: number, length = 2) => String(part).padStart(length, "0");
  return `${pad(value.getFullYear(), 4)}-${pad(value.getMonth() + 1)}-${pad(value.getDate())}T${pad(value.getHours())}:${pad(value.getMinutes())}:${pad(value.getSeconds())}.${pad(value.getMilliseconds(), 3)}`;
}
function instant(value: string) {
  if (!value) return null;
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) throw new Error("请填写有效的日期和时间");
  return date.toISOString();
}

function microseconds(value: string) {
  const milliseconds = Date.parse(value);
  if (!Number.isFinite(milliseconds)) throw new Error("请填写有效的日期和时间");
  const fraction = /\.(\d+)Z$/.exec(value)?.[1] ?? "";
  return BigInt(milliseconds) * 1000n + BigInt(fraction.padEnd(6, "0").slice(3, 6));
}

export default function DocumentMetadata({
  document,
  library,
  onChanged,
  onDraftState,
}: {
  document: Document;
  library?: Library;
  onChanged: () => Promise<void>;
  onDraftState?: (dirty: boolean, busy: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [editing, setEditing] = useState<"metadata" | "validity">();
  const [snapshot, setSnapshot] = useState<Metadata>();
  const [title, setTitle] = useState("");
  const [source, setSource] = useState("");
  const [attribution, setAttribution] = useState("");
  const [securityLevel, setSecurityLevel] = useState<SecurityLevel>();
  const [from, setFrom] = useState("");
  const [until, setUntil] = useState("");
  const [replacement, setReplacement] = useState<number>();
  const [removeRestricted, setRemoveRestricted] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [conflict, setConflict] = useState(false);
  const [historyOpen, setHistoryOpen] = useState(false);
  useEffect(() => { setHistoryOpen(false); }, [document.id]);
  const metadata = useQuery({
    queryKey: ["document-metadata", document.id, document.version],
    queryFn: ({ signal }) =>
      api<Metadata>(`/documents/${document.id}/metadata`, { signal }),
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: "always",
    refetchInterval: editing ? 5000 : false,
  });
  const hidden =
    metadata.error instanceof ApiError &&
    [401, 403, 404].includes(metadata.error.status);
  const dirty = !!editing && !!snapshot && (editing === "metadata"
    ? title !== snapshot.title || source !== snapshot.source || attribution !== snapshot.attribution || securityLevel !== (snapshot.securityLevel ?? undefined)
    : from !== localTime(snapshot.effectiveFrom) || until !== localTime(snapshot.expiresAt)
      || replacement !== (snapshot.replacementDocumentId ?? undefined) || removeRestricted);
  const changed = !!snapshot && (conflict || !!metadata.data && metadata.data.version !== snapshot.version);
  const editable = !!metadata.data && (editing === "metadata" ? metadata.data.canEdit : metadata.data.canManageValidity);
  const leaseEnabled = editing === "metadata" && snapshot?.documentId === document.id &&
    document.status === "PUBLISHED" && document.parseState === "READY";
  const lease = useEditLease(document.id, leaseEnabled && !hidden, true);
  const blocked = changed || metadata.isError || !editable || (leaseEnabled && !lease.canWrite);
  useEffect(() => {
    onDraftState?.(dirty, busy);
    const active = dirty || busy;
    window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "metadata", dirty: active } }));
    const unload = (event: BeforeUnloadEvent) => { if (active) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", unload);
    return () => {
      window.removeEventListener("beforeunload", unload);
      onDraftState?.(false, false);
      window.dispatchEvent(new CustomEvent("knowledge-reader-dirty", { detail: { documentId: document.id, source: "metadata", dirty: false } }));
    };
  }, [dirty, busy, document.id, onDraftState]);
  function clearDraft() {
    setEditing(undefined); setSnapshot(undefined); setConflict(false); setError("");
    setTitle(""); setSource(""); setAttribution(""); setFrom(""); setUntil("");
    setReplacement(undefined); setRemoveRestricted(false);
    setSecurityLevel(undefined);
  }
  useEffect(() => { clearDraft(); }, [document.id]);
  useEffect(() => {
    if (metadata.isError || (metadata.data && !metadata.data.canViewHistory)) setHistoryOpen(false);
  }, [metadata.isError, metadata.data]);
  useEffect(() => {
    if (hidden || (!!editing && !!metadata.data && !editable)) clearDraft();
  }, [hidden, editing, metadata.data, editable]);
  const candidates = useQuery({
    queryKey: ["replacement-candidates", document.libraryId, document.id],
    queryFn: ({ signal }) =>
      api<Document[]>(`/libraries/${document.libraryId}/documents`, { signal }),
    enabled:
      editing === "validity" && !!metadata.data?.canManageValidity && !hidden,
    retry: false,
    gcTime: 0,
  });
  function fillDraft(value: Metadata, kind: "metadata" | "validity") {
    setSnapshot(value);
    setTitle(value.title);
    setSource(value.source);
    setAttribution(value.attribution);
    setSecurityLevel(value.securityLevel ?? undefined);
    setFrom(localTime(value.effectiveFrom));
    setUntil(localTime(value.expiresAt));
    setReplacement(value.replacementDocumentId ?? undefined);
    setRemoveRestricted(false);
    setError("");
    setConflict(false);
    setEditing(kind);
  }
  function open(kind: "metadata" | "validity") {
    const value = metadata.data;
    if (!value || metadata.isFetching || hidden || !(kind === "metadata" ? value.canEdit : value.canManageValidity)) return;
    fillDraft(value, kind);
  }
  function close() {
    if (busy) return;
    if (dirty) modal.confirm({ title: "资料修改尚未保存，确定关闭？", zIndex: 1800,
      okText: "放弃修改并关闭", cancelText: "继续编辑", onOk: clearDraft });
    else clearDraft();
  }
  function reload() {
    if (busy || !editing) return;
    const kind = editing;
    const load = async () => {
      const result = await metadata.refetch();
      if (result.isError || !result.data) return;
      if (!(kind === "metadata" ? result.data.canEdit : result.data.canManageValidity)) { clearDraft(); return; }
      fillDraft(result.data, kind);
    };
    if (dirty) modal.confirm({ title: "放弃当前草稿并载入最新资料？", zIndex: 1800,
      okText: "放弃草稿并载入", cancelText: "保留草稿", onOk: load });
    else void load();
  }
  async function save() {
    if (!snapshot || snapshot.documentId !== document.id || busy || hidden || blocked) return;
    setError("");
    try {
      let body: unknown;
      if (editing === "metadata") {
        if (!securityLevel) throw new Error("请选择资料密级");
        if (!title.trim() || [...title.trim()].length > 200)
          throw new Error("资料标题需1至200个字符");
        if ([...source].length > 512 || [...attribution].length > 120)
          throw new Error("资料来源最多512字符，署名作者最多120字符");
        body = {
          title: title.trim(),
          source,
          attribution,
          securityLevel,
          version: snapshot.version,
        };
      } else {
        const effectiveFrom =
            from === localTime(snapshot.effectiveFrom)
              ? snapshot.effectiveFrom
              : instant(from),
          expiresAt =
            until === localTime(snapshot.expiresAt)
              ? snapshot.expiresAt
              : instant(until);
        if (
          effectiveFrom &&
          expiresAt &&
          microseconds(effectiveFrom) >= microseconds(expiresAt)
        )
          throw new Error("到期时间必须晚于生效时间");
        if (
          snapshot.replacementRestricted &&
          replacement === undefined &&
          !removeRestricted
        )
          throw new Error("请明确移除受限替代关系，或选择一份可访问的替代资料");
        body = {
          effectiveFrom,
          expiresAt,
          replacementDocumentId: replacement ?? null,
          version: snapshot.version,
        };
      }
      setBusy(true);
      const options = json("PUT", body);
      await api(
        `/documents/${document.id}/${editing === "metadata" ? "metadata/v2" : "validity"}`,
        leaseEnabled ? { ...options, headers: { ...options.headers, ...lease.headers() } } : options,
      );
      clearDraft();
      message.success(
        editing === "metadata" ? "资料信息已保存" : "有效期与替代关系已保存",
      );
      try {
        await onChanged();
        await cache.invalidateQueries({ queryKey: ["document-metadata", document.id] });
      } catch {
        message.warning("资料已保存，页面刷新未完成，请重新打开资料查看。");
      }
    } catch (failure) {
      if (
        failure instanceof ApiError &&
        [401, 403, 404].includes(failure.status)
      ) {
        clearDraft();
        await metadata.refetch();
      } else if (failure instanceof ApiError && failure.status === 409) {
        if (leaseEnabled) void lease.refresh();
        const latest = await metadata.refetch();
        if (latest.data && latest.data.version !== snapshot.version) setConflict(true);
        else setError(failure.message + "。当前草稿已保留，请核对后重试。");
      } else
        setError(
          failure instanceof Error ? failure.message : "保存未完成，请重试",
        );
    } finally {
      setBusy(false);
    }
  }
  const current = metadata.data;
  return (
    <section className="document-metadata" aria-label="资料信息与有效期">
      {hidden ? (
        <Alert
          type="warning"
          showIcon
          message="资料访问范围已变化，请重新打开资料"
        />
      ) : metadata.isError ? (
        <Alert
          type="error"
          message="资料信息读取失败"
          action={
            <Button onClick={() => void metadata.refetch()}>
              重试资料信息
            </Button>
          }
        />
      ) : metadata.isFetching || !current ? (
        <Spin size="small" aria-label="正在读取资料信息" />
      ) : (
        <>
          <div className="metadata-heading">
            <h3>资料信息与有效期</h3>
            <Tag
              color={current.validityState === "ACTIVE" ? "green" : "orange"}
            >
              {states[current.validityState] ?? current.validityState}
            </Tag>
          </div>
          <dl className="metadata-details">
            <div><dt>资料密级</dt><dd>{current.securityLevel ? securityLevels[current.securityLevel] : "未分级"}</dd></div>
            <div>
              <dt>署名作者（展示）</dt>
              <dd>{current.attribution || "未填写"}</dd>
            </div>
            <div>
              <dt>资料来源</dt>
              <dd>{current.source || "未填写"}</dd>
            </div>
            <div>
              <dt>生效时间</dt>
              <dd>
                {current.effectiveFrom
                  ? new Date(current.effectiveFrom).toLocaleString()
                  : "不限制"}
              </dd>
            </div>
            <div>
              <dt>到期时间</dt>
              <dd>
                {current.expiresAt
                  ? new Date(current.expiresAt).toLocaleString()
                  : "不限制"}
              </dd>
            </div>
            <div>
              <dt>替代资料</dt>
              <dd>
                {current.replacementRestricted
                  ? "目标资料访问受限"
                  : current.replacementTitle || "未设置"}
              </dd>
            </div>
            <div>
              <dt>更新时间</dt>
              <dd>{new Date(current.updatedAt).toLocaleString()}</dd>
            </div>
          </dl>
          {current.validityState !== "ACTIVE" && (
            <Alert
              type="warning"
              showIcon
              message="此资料已退出默认搜索。使用前请核对有效期及替代资料。"
            />
          )}
          <Space className="metadata-actions" wrap>
            {current.canViewHistory && (
              <Button onClick={() => setHistoryOpen(true)}>资料信息变更历史</Button>
            )}
            {current.canEdit && library?.state === "ACTIVE" && (
              <Button onClick={() => open("metadata")}>编辑资料信息</Button>
            )}
            {current.canManageValidity && library?.state === "ACTIVE" && (
              <Button onClick={() => open("validity")}>管理有效期</Button>
            )}
          </Space>
        </>
      )}
      <Modal
        title={editing === "metadata" ? "编辑资料信息" : "管理有效期与替代关系"}
        open={!!editing && !hidden}
        onCancel={close}
        onOk={() => void save()}
        okText="保存"
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{ disabled: blocked }}
        cancelButtonProps={{ disabled: busy }}
        closable={!busy}
        keyboard={!busy}
        maskClosable={!busy}
        destroyOnHidden
      >
        {leaseEnabled && <EditLease lease={lease} disabled={busy || metadata.isError} dirty={dirty} />}
        {changed && <Alert className="content-alert" type="warning" showIcon message="资料已有新版本，当前草稿未覆盖"
          description="核对并复制需要保留的内容，再载入最新资料继续编辑。"
          action={<Button onClick={reload} loading={metadata.isFetching}>载入最新资料</Button>} />}
        {metadata.isError && !hidden && <Alert className="content-alert" type="error" showIcon message="暂时无法核对资料状态，保存已暂停"
          action={<Button onClick={() => void metadata.refetch()}>重新核对</Button>} />}
        {error && (
          <Alert
            className="content-alert"
            type="error"
            showIcon
            message={error}
          />
        )}
        {editing === "metadata" ? (
          <Form layout="vertical" disabled={busy || blocked}>
            <Form.Item label="资料密级" required extra="密级用于资料管理，实际访问仍按知识库和资料授权控制。">
              <Select aria-label="资料密级" value={securityLevel} placeholder="请选择资料密级"
                options={Object.entries(securityLevels).map(([value, label]) => ({ value, label }))}
                onChange={setSecurityLevel} />
            </Form.Item>
            <Form.Item label="资料标题" required>
              <Input
                aria-label="资料标题"
                value={title}
                onChange={(event) => setTitle(event.target.value)}
              />
            </Form.Item>
            <Form.Item
              label="署名作者（展示）"
              extra="用于说明原资料署名，不改变上传账号。"
            >
              <Input
                aria-label="署名作者"
                value={attribution}
                onChange={(event) => setAttribution(event.target.value)}
              />
            </Form.Item>
            <Form.Item label="资料来源" extra="可填写来源说明或原始地址。">
              <Input.TextArea
                aria-label="资料来源"
                value={source}
                autoSize={{ minRows: 2, maxRows: 5 }}
                onChange={(event) => setSource(event.target.value)}
              />
            </Form.Item>
          </Form>
        ) : (
          <Form layout="vertical">
            <p className="muted">
              时间按本机时区填写，服务器统一判定。生效时间包含，到期时间不包含；留空表示不限制。
            </p>
            <Form.Item label="生效时间">
              <input
                className="ant-input metadata-date-input"
                aria-label="生效时间"
                type="datetime-local"
                step="0.001"
                min="1000-01-01T00:00"
                max="9999-12-31T23:59:59.999"
                value={from}
                onChange={(event) => setFrom(event.target.value)}
              />
            </Form.Item>
            <Form.Item label="到期时间">
              <input
                className="ant-input metadata-date-input"
                aria-label="到期时间"
                type="datetime-local"
                step="0.001"
                min="1000-01-01T00:00"
                max="9999-12-31T23:59:59.999"
                value={until}
                onChange={(event) => setUntil(event.target.value)}
              />
            </Form.Item>
            <Form.Item
              label="替代资料"
              extra="限本知识库已发布且解析完成的可访问资料。下游资料生效时，旧资料退出默认搜索；若需永久退出旧资料，请同时设置到期时间。"
            >
              <Select<number>
                aria-label="替代资料"
                placeholder="不设置替代资料"
                allowClear
                showSearch
                optionFilterProp="label"
                loading={candidates.isFetching}
                value={replacement}
                onChange={(value) => setReplacement(value)}
                options={(candidates.data ?? [])
                  .filter(
                    (candidate) =>
                      candidate.id !== document.id &&
                      candidate.status === "PUBLISHED" &&
                      candidate.parseState === "READY",
                  )
                  .map((candidate) => ({
                    value: candidate.id,
                    label: candidate.title,
                  }))}
              />
            </Form.Item>
            {candidates.isError && (
              <Alert
                type="error"
                message="替代资料列表读取失败，请重新打开后重试"
              />
            )}
            {snapshot?.replacementRestricted && (
              <Alert
                type="warning"
                message="当前替代资料访问受限，保存前需要明确处理替代关系。"
                description={
                  <Checkbox
                    checked={removeRestricted}
                    onChange={(event) =>
                      setRemoveRestricted(event.target.checked)
                    }
                  >
                    移除当前受限替代关系
                  </Checkbox>
                }
              />
            )}
          </Form>
        )}
      </Modal>
      <MetadataHistory documentId={document.id} open={historyOpen && !hidden} onClose={() => setHistoryOpen(false)} />
    </section>
  );
}
