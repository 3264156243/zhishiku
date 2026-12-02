import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Alert, Button, Drawer, Empty, Select, Space, Table, Tabs } from "antd";
import { api } from "../api";

interface Event { id: number; documentId: number; actor: string; actorName?: string; action: string; reason?: string; createdAt: string }
interface Page { items: Event[]; nextBefore: number | null }
const actions: Record<string, string> = { DOCUMENT_RECYCLED: "移入回收站", DOCUMENT_RESTORED: "恢复资料", DOCUMENT_PERMANENTLY_ERASED: "永久删除", HOLD_PLACED: "设置冻结", HOLD_RELEASED: "解除冻结", PURGE_BLOCKED: "冻结阻止销毁", CLEANUP_BLOCKED: "冻结阻止清理" };
const systemActions: Record<string, string> = {
  LIBRARY_ENTERPRISE_VISIBILITY_WIDENED: "企业共享库改为全企业可见",
  LIBRARY_ENTERPRISE_VISIBILITY_RESTRICTED: "企业共享库改为仅授权成员可见",
};
const time = (value: string) => new Date(value).toLocaleString("zh-CN");

function Lifecycle() {
  const [library, setLibrary] = useState<number>();
  const [kind, setKind] = useState("operations");
  const [cursors, setCursors] = useState<number[]>([]);
  const [detail, setDetail] = useState<Event>();
  const scopes = useQuery({ queryKey: ["audit-scopes"], queryFn: () => api<{id: number; name: string}[]>("/audit/libraries"), retry: false, refetchInterval: 5000 });
  const selected = library ?? scopes.data?.[0]?.id;
  const permitted = !scopes.isError && !!scopes.data?.some(l => l.id === selected);
  const events = useQuery({ queryKey: ["lifecycle-audit", selected, kind, cursors.at(-1)], enabled: permitted, queryFn: () => api<Page>(`/audit/libraries/${selected}/events?kind=${kind}${cursors.length ? `&before=${cursors.at(-1)}` : ""}`), retry: false, refetchInterval: 3000 });
  const visible = permitted && !events.isError;
  const currentDetail = visible ? events.data?.items.find(e => e.id === detail?.id && detail?.action === e.action) : undefined;
  function reset() { setCursors([]); setDetail(undefined); }
  return <>
    <div className="toolbar"><Space wrap>
      <Select aria-label="审计知识库" style={{ minWidth: 210, maxWidth: "100%" }} placeholder="选择审计知识库" value={permitted ? selected : undefined} options={scopes.isError ? [] : scopes.data?.map(l => ({ value: l.id, label: l.name }))} onChange={id => { setLibrary(id); reset(); }} />
      <Select aria-label="审计记录类型" value={kind} options={[{value: "operations", label: "回收与销毁"}, {value: "retention", label: "保留冻结"}]} onChange={value => { setKind(value); reset(); }} />
      <Button onClick={() => { void scopes.refetch(); if(permitted) void events.refetch(); }}>刷新记录</Button>
    </Space></div>
    <p className="muted">仅展示已授权库的操作记录。资料按编号标识，审计权限不包含正文或原件访问。</p>
    {scopes.isError || events.isError || (!!selected && !permitted) ? <Alert type="warning" message="审计记录暂不可用，内容已隐藏" /> : null}
    {!selected && !scopes.isPending && !scopes.isError ? <Empty description="暂无审计范围，请联系管理员在账号管理中分配审计权限" /> : <Table<Event> aria-label="资料生命周期审计" rowKey="id" loading={scopes.isPending || events.isLoading} dataSource={visible ? events.data?.items : []} pagination={false} scroll={{x: 650}} columns={[
      {title: "时间", dataIndex: "createdAt", render: time}, {title: "资料编号", dataIndex: "documentId"},
      {title: "操作者", dataIndex: "actor", render: (_, e) => e.actorName ? `${e.actorName}（${e.actor}）` : e.actor},
      {title: "操作", dataIndex: "action", render: value => actions[value] ?? value},
      ...(kind === "retention" ? [{title: "冻结原因", key: "reason", render: (_: unknown, e: Event) => <Button type="link" onClick={() => setDetail(e)}>查看原因</Button>}] : []),
    ]} />}
    <Space style={{marginTop: 16}}><Button disabled={!visible || !cursors.length} onClick={() => { setCursors(c => c.slice(0,-1)); setDetail(undefined); }}>较新记录</Button><Button disabled={!visible || !events.data?.nextBefore} onClick={() => { setCursors(c => [...c, events.data!.nextBefore!]); setDetail(undefined); }}>较早记录</Button><span className="muted">每页最多20条</span></Space>
    <Drawer title="冻结审计详情" open={!!detail} onClose={() => setDetail(undefined)} width="min(520px, 100vw)" destroyOnHidden>
      {currentDetail ? <><p>资料编号：{currentDetail.documentId}</p><p>操作者：{currentDetail.actor}</p><p>操作：{actions[currentDetail.action] ?? currentDetail.action}</p><p>时间：{time(currentDetail.createdAt)}</p><p style={{whiteSpace: "pre-wrap", overflowWrap: "anywhere"}}>{currentDetail.reason}</p></> : <Alert type="warning" message="审计记录暂不可用，内容已隐藏" />}
    </Drawer>
  </>;
}
function Recent() {
  const audit = useQuery({queryKey:["audit"], queryFn:()=>api<Record<string,unknown>[]>("/admin/audit"), retry:false, refetchInterval:5000});
  return <>{audit.isError && <Alert type="error" message="审计记录暂不可用，内容已隐藏" />}<Table rowKey="id" loading={audit.isLoading} dataSource={audit.isError ? [] : audit.data} scroll={{x:700}} columns={[{title:"时间",dataIndex:"createdAt",render:time},{title:"操作者",dataIndex:"actor"},{title:"动作",dataIndex:"action",render:(value: string) => systemActions[value] ?? value},{title:"资源类型",dataIndex:"resourceType"},{title:"资源ID",dataIndex:"resourceId"}]} /><p className="muted">最近100条系统操作，不包含密码或文档正文。</p></>;
}
export default function Audit({admin}: {admin: boolean}) {
  return <Tabs destroyOnHidden defaultActiveKey="lifecycle" items={[{key:"lifecycle",label:"资料生命周期",children:<Lifecycle />},...(admin ? [{key:"system",label:"系统操作",children:<Recent />}] : [])]} />;
}
