import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Dropdown, Modal, Select, Space, Table, Tag } from "antd";
import { api, ApiError, json } from "../api";
import type { Library } from "../api";
import LibraryPermissions from "../components/LibraryPermissions";
import LibraryActions from "../components/LibraryActions";
import DepartmentSharing from "../components/DepartmentSharing";
import LibraryAccessEntry from "../components/LibraryAccessEntry";
import LibraryGroupGrants from "../components/LibraryGroupGrants";
import EnterpriseVisibility from "../components/EnterpriseVisibility";
import WebCaptureSettings from "../components/WebCaptureSettings";

export default function LibraryManagement({ admin }: { admin: boolean }) {
  const query = useQuery({ queryKey: ["manageable-libraries"], queryFn: ({ signal }) => api<Library[]>("/libraries/manageable", { signal }), gcTime: 0, refetchInterval: 5000 });
  const cache = useQueryClient();
  const { message } = App.useApp();
  const [memberId, setMemberId] = useState<number>();
  const [policy, setPolicy] = useState<Library>();
  const [mode, setMode] = useState("INDEPENDENT_REVIEW");
  const [busy, setBusy] = useState(false);
  const [accessSettings, setAccessSettings] = useState<{ libraryId: number; kind: "entry" | "groups" | "visibility" }>();
  const data = query.isError ? [] : query.data ?? [];
  const selected = data.find(l => l.id === memberId);
  const settingsLibrary = data.find(l => l.id === accessSettings?.libraryId);
  useEffect(() => { if (accessSettings && !query.isFetching && !settingsLibrary) setAccessSettings(undefined); }, [accessSettings, query.isFetching, settingsLibrary]);
  return <section className="library-management">
    {admin && <WebCaptureSettings />}
    <Alert type="info" showIcon message="管理授权与内容访问分别配置" description="系统管理员可管理全部知识库。需要查看资料时，在成员权限中为自己明确授予阅读权限，操作将记录到审计。" />
    {query.isError && <Alert type="error" message={(query.error as Error).message} action={<Button onClick={() => void query.refetch()}>重试</Button>} />}
    <Table rowKey="id" loading={query.isFetching} dataSource={data} scroll={{ x: 850 }} pagination={{ pageSize: 10 }} columns={[
      { title: "知识库", render: (_, l: Library) => <div>
        <div>{l.name}</div>
        {l.libraryType === "ENTERPRISE" && <small className="muted">
          {l.visibility === "ENTERPRISE_MEMBERS" ? "全企业员工" : "仅授权成员"}
        </small>}
      </div> },
      { title: "状态", render: (_, l: Library) => <Tag>{l.state === "ACTIVE" ? "活动" : "已归档"}</Tag> },
      { title: "发布流程", render: (_, l: Library) => l.publishMode === "DIRECT_PUBLISH" ? "授权直接发布" : "独立审核" },
      { title: "管理", render: (_, l: Library) => <Space wrap>
        <Button onClick={() => setMemberId(l.id)}>成员权限</Button>
        <Button disabled={l.state !== "ACTIVE"} onClick={() => { setPolicy(l); setMode(l.publishMode ?? "INDEPENDENT_REVIEW"); }}>发布流程</Button>
        <LibraryActions library={l} onRemoved={() => void cache.invalidateQueries()} />
        <DepartmentSharing library={l} />
        <Dropdown trigger={["click"]} destroyOnHidden menu={{ items: [
          ...(admin && l.libraryType === "ENTERPRISE"
            ? [{ key: "visibility", label: "可见范围", disabled: l.state !== "ACTIVE" }]
            : []),
          { key: "entry", label: "访问申请入口", disabled: l.state !== "ACTIVE" },
          { key: "groups", label: "用户组授权" },
        ], onClick: ({ key }) => setAccessSettings({ libraryId: l.id, kind: key as "entry" | "groups" | "visibility" }) }}>
          <Button>访问设置</Button>
        </Dropdown>
      </Space> },
    ]} />
    {selected && <LibraryPermissions key={selected.id} library={selected} open onClose={() => setMemberId(undefined)} />}
    {settingsLibrary && <LibraryAccessEntry library={settingsLibrary} open={accessSettings?.kind === "entry"} onClose={() => setAccessSettings(undefined)} hideTrigger />}
    {settingsLibrary && <LibraryGroupGrants library={settingsLibrary} open={accessSettings?.kind === "groups"} onClose={() => setAccessSettings(undefined)} hideTrigger />}
    {admin && settingsLibrary?.libraryType === "ENTERPRISE" &&
      settingsLibrary.visibility && accessSettings?.kind === "visibility" &&
      <EnterpriseVisibility key={settingsLibrary.id} library={settingsLibrary} onClose={() => setAccessSettings(undefined)} />}
    <Modal title={`发布流程 · ${policy?.name ?? ""}`} open={!!policy} onCancel={() => !busy && setPolicy(undefined)} confirmLoading={busy} okText="保存流程" onOk={async () => {
      if (!policy) return;
      setBusy(true);
      try { await api(`/libraries/${policy.id}/publish-mode`, json("PUT", { mode, version: policy.version })); setPolicy(undefined); await cache.invalidateQueries(); message.success("发布流程已保存"); }
      catch (error) {
        if (error instanceof ApiError && error.status === 409) {
          const refreshed = await query.refetch();
          const latest = refreshed.data?.find(l => l.id === policy.id);
          if (latest) { setPolicy(latest); setMode(latest.publishMode ?? "INDEPENDENT_REVIEW"); message.warning("发布流程已由他人修改，已加载最新设置，请确认后重新保存。"); }
          else { setPolicy(undefined); message.warning("知识库当前不可管理，请刷新列表。"); }
        } else message.error((error as Error).message);
      }
      finally { setBusy(false); }
    }}><Select aria-label="发布流程" disabled={busy} style={{ width: "100%" }} value={mode} onChange={setMode} options={[{ value: "INDEPENDENT_REVIEW", label: "独立审核：提交人与审核人分离" }, { value: "DIRECT_PUBLISH", label: "授权直接发布：作者需同时有编辑与发布权限" }]} /><p className="muted" style={{ marginTop: 16 }}>现有知识库保持独立审核。直接发布只开放给明确拥有发布权限的成员；审核中的资料仍可继续审核。</p></Modal>
  </section>;
}
