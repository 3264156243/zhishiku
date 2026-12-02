import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Drawer, Empty, Pagination, Spin, Tag } from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import { api, ApiError } from "../api";
import "./MetadataHistory.css";
import { securityLevels } from "../securityLevels";
import type { SecurityLevel } from "../securityLevels";

interface Snapshot {
  title: string;
  source: string;
  attribution: string;
  effectiveFrom: string | null;
  expiresAt: string | null;
  replacementDocumentId: number | null;
  replacementTitle: string | null;
  replacementRestricted: boolean;
  documentVersion: number;
  classificationCaptured: boolean;
  securityLevelCaptured: boolean;
  securityLevel: SecurityLevel | null;
  folderId: number | null;
  folderPath: string | null;
  tags: { id: number; name: string }[];
}
interface HistoryItem {
  id: number;
  kind: "UPGRADE_BASELINE" | "INITIAL_BASELINE" | "METADATA_SAVED" | "VALIDITY_SAVED" | "CLASSIFICATION_BASELINE" | "CLASSIFICATION_SAVED";
  actorName: string | null;
  recordedAt: string;
  before: Snapshot | null;
  after: Snapshot;
  changedFields: string[];
}
interface HistoryPage {
  documentId: number;
  total: number;
  page: number;
  size: number;
  items: HistoryItem[];
}
const labels: Record<string, string> = {
  title: "资料标题", source: "资料来源", attribution: "展示署名",
  effectiveFrom: "生效时间", expiresAt: "到期时间", replacementDocumentId: "替代资料",
  folderId: "归类目录", tags: "资料标签",
  securityLevel: "资料密级",
};
const kinds: Record<HistoryItem["kind"], string> = {
  UPGRADE_BASELINE: "升级时基线", INITIAL_BASELINE: "首次修改前基线",
  METADATA_SAVED: "资料信息保存", VALIDITY_SAVED: "有效期保存",
  CLASSIFICATION_BASELINE: "首次归类前基线", CLASSIFICATION_SAVED: "目录与标签整理",
};
function value(snapshot: Snapshot, field: string) {
  if (field === "securityLevel") return !snapshot.securityLevelCaptured ? "此前未采集"
    : snapshot.securityLevel ? securityLevels[snapshot.securityLevel] : "未分级";
  if (field === "folderId" || field === "tags") {
    if (!snapshot.classificationCaptured) return "此前未采集";
    return field === "folderId" ? snapshot.folderPath || "未归入目录"
      : snapshot.tags.length ? snapshot.tags.map(tag => tag.name).join("、") : "未设置标签";
  }
  if (field === "replacementDocumentId") return snapshot.replacementRestricted
    ? "目标资料访问受限" : snapshot.replacementTitle ? `${snapshot.replacementTitle}（当前标题）` : "未设置";
  if (field === "effectiveFrom" || field === "expiresAt") return snapshot[field]
    ? `${new Date(snapshot[field]).toLocaleString("zh-CN")}\nUTC ${snapshot[field]}` : "不限制";
  if (field === "title" || field === "source" || field === "attribution") return snapshot[field] || "未填写";
  return "—";
}

export default function MetadataHistory({ documentId, open, onClose }: {
  documentId: number; open: boolean; onClose: () => void;
}) {
  const [page, setPage] = useState(0);
  useEffect(() => { setPage(0); }, [documentId, open]);
  const history = useQuery({
    queryKey: ["metadata-history", documentId, page],
    queryFn: ({ signal }) => api<HistoryPage>(`/documents/${documentId}/metadata/history?page=${page}&size=10`, { signal }),
    enabled: open,
    refetchInterval: open ? 5000 : false,
    refetchOnWindowFocus: "always",
    gcTime: 0,
    retry: false,
  });
  // Never keep displaying snapshots after a failed refresh or authorization change.
  const data = open && !history.isError ? history.data : undefined;
  const restricted = history.error instanceof ApiError && [401, 403, 404].includes(history.error.status);
  useEffect(() => {
    if (data && page > 0 && page * 10 >= data.total) setPage(Math.max(0, Math.ceil(data.total / 10) - 1));
  }, [data, page]);
  return <Drawer title="资料信息变更历史" open={open} onClose={onClose} width="min(900px, 100vw)"
    rootClassName="metadata-history-drawer" destroyOnHidden>
    <Alert showIcon type="info" className="content-alert" message="记录资料信息的显式保存"
      description="记录资料信息及目录、标签整理的显式保存，不记录正文与审批，也不逐条补记目录或标签重命名、删除造成的影响。旧记录的归类可能未采集；已采集的目录路径、标签名为保存时快照。状态版本与正文版本不同，可能跳号。基线不补造此前历史；替代资料仍按当前权限和当前标题展示。时间另列原始UTC值，保留微秒差异。" />
    <div className="metadata-history-toolbar">
      <span className="muted" aria-live="polite">{data ? `共 ${data.total} 条记录` : ""}</span>
      <Button icon={<ReloadOutlined aria-hidden />} loading={history.isFetching}
        onClick={() => void history.refetch()}>刷新变更历史</Button>
    </div>
    {history.isError ? <Alert showIcon type={restricted ? "warning" : "error"}
      message={restricted ? "历史访问范围已变化" : "变更历史读取失败"}
      description={restricted ? "当前负责人身份或资料访问权限已变化，旧记录已隐藏。" : "旧记录已隐藏，请刷新重试。"} />
      : history.isLoading ? <Spin aria-label="正在读取变更历史" />
      : data?.items.length ? <div className="metadata-history-list">{data.items.map(item => {
        const baseline = item.before === null;
        return <article className="metadata-history-entry" key={item.id} aria-label={kinds[item.kind]}>
          <div className="metadata-history-entry-heading"><h3>{kinds[item.kind]}</h3>
            <Tag>状态版本 {item.after.documentVersion}</Tag></div>
          <p className="metadata-history-entry-meta"><time dateTime={item.recordedAt}>{new Date(item.recordedAt).toLocaleString("zh-CN")}</time>
            <span>{item.actorName || (baseline ? "系统基线（操作者未追溯）" : "操作者未记录")}</span></p>
          {baseline ? <>
            <p className="muted">{item.kind === "UPGRADE_BASELINE" ? "系统升级时保存的当时状态，升级前的修改过程未记录。" : item.kind === "CLASSIFICATION_BASELINE" ? "首次记录目录与标签整理之前保存的归类状态，更早的归类过程未追溯。" : "第一次显式修改之前保存的状态，更早的修改过程未记录。"}</p>
            <dl className="metadata-history-snapshot">{Object.keys(labels).map(field => <div key={field}><dt>{labels[field]}</dt><dd>{value(item.after, field)}</dd></div>)}</dl>
          </> : item.changedFields.length ? <table className="metadata-history-diff">
            <caption>本次保存的字段变化</caption>
            <thead><tr><th scope="col">字段</th><th scope="col">保存前</th><th scope="col">保存后</th></tr></thead>
            <tbody>{item.changedFields.map(field => <tr key={field}><th scope="row">{labels[field] || "资料字段"}</th><td>{value(item.before!, field)}</td><td>{value(item.after, field)}</td></tr>)}</tbody>
          </table> : <p className="muted">本次保存未改变所列字段，资料状态版本已更新。</p>}
        </article>;
      })}</div> : <Empty description="暂无显式保存记录，首次修改时会记录基线与变更。" />}
    {data && data.total > 10 && <Pagination className="metadata-history-pagination" current={page + 1}
      pageSize={10} total={data.total} showSizeChanger={false} simple onChange={next => setPage(next - 1)} />}
  </Drawer>;
}
