import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Empty, InputNumber, Modal, Select, Space, Switch, Table, Tag } from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import { api, ApiError, json } from "../api";
import "./GovernanceTasks.css";

interface GovernanceTodo {
  documentId: number;
  libraryId: number;
  libraryName: string;
  title: string;
  expiresAt: string;
  stage: "DUE_SOON" | "EXPIRED";
  acknowledged: boolean;
  acknowledgedAt: string | null;
  deliveredAt: string | null;
}
interface TodoPage {
  asOf: string;
  total: number;
  page: number;
  size: number;
  items: GovernanceTodo[];
}
interface ReminderPolicy {
  libraryId: number;
  libraryName: string;
  libraryState: string;
  enabled: boolean;
  advanceDays: number;
  policyVersion: number;
  canEdit: boolean;
}

export default function GovernanceTasks({ read, onDirtyChange }: { read: (id: number) => void; onDirtyChange?: (dirty: boolean) => void }) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [state, setState] = useState("pending");
  const [page, setPage] = useState(0);
  const [busy, setBusy] = useState<number>();
  const [policyId, setPolicyId] = useState<number>();
  const [policySnapshot, setPolicySnapshot] = useState<ReminderPolicy>();
  const [advanceDays, setAdvanceDays] = useState<number | null>(7);
  const [policyEnabled, setPolicyEnabled] = useState(true);
  const [policyDirty, setPolicyDirty] = useState(false);
  const [policyBusy, setPolicyBusy] = useState(false);
  const [policyOpen, setPolicyOpen] = useState(false);
  useEffect(() => {
    const active = policyDirty || policyBusy;
    onDirtyChange?.(active);
    const unload = (event: BeforeUnloadEvent) => { if (active) { event.preventDefault(); event.returnValue = ""; } };
    window.addEventListener("beforeunload", unload);
    return () => { onDirtyChange?.(false); window.removeEventListener("beforeunload", unload); };
  }, [policyDirty, policyBusy, onDirtyChange]);
  const policies = useQuery({
    queryKey: ["reminder-policies"],
    queryFn: ({ signal }) => api<ReminderPolicy[]>("/governance-todos/policies", { signal }),
    enabled: policyOpen,
    refetchInterval: policyOpen ? 5000 : false,
    refetchOnWindowFocus: "always",
    gcTime: 0,
    retry: false,
  });
  const policyData = policies.isError ? undefined : policies.data;
  const currentPolicy = policyData?.find(item => item.libraryId === policyId);
  function loadPolicy(value: ReminderPolicy) {
    setPolicyId(value.libraryId);
    setPolicySnapshot(value);
    setAdvanceDays(value.advanceDays);
    setPolicyEnabled(value.enabled);
    setPolicyDirty(false);
  }
  useEffect(() => {
    if (policies.isError) {
      if (policies.error instanceof ApiError && [401,403,404].includes(policies.error.status)) {
        setPolicySnapshot(undefined); setPolicyId(undefined); setPolicyDirty(false);
      }
      return;
    }
    if (!policyData) return;
    const selected = policyData.find(item => item.libraryId === policyId) ?? policyData[0];
    if (!selected) { setPolicySnapshot(undefined); setPolicyId(undefined); setPolicyDirty(false); return; }
    if (selected.libraryId !== policyId || !policySnapshot || (!policyDirty && selected.policyVersion !== policySnapshot.policyVersion)) loadPolicy(selected);
  }, [policyData, policyId, policyDirty, policySnapshot, policies.isError, policies.error]);
  function closePolicy() {
    if (policyBusy) return;
    const close = () => { setPolicyOpen(false); setPolicyDirty(false); setPolicySnapshot(undefined); };
    if (policyDirty) modal.confirm({ title: "提醒设置尚未保存，确定关闭？", zIndex: 1800,
      okText: "放弃修改并关闭", cancelText: "继续编辑", onOk: close }); else close();
  }
  function selectPolicy(value: ReminderPolicy) {
    if (policyDirty) modal.confirm({ title: "放弃当前修改并切换知识库？", zIndex: 1800,
      okText: "放弃并切换", cancelText: "继续编辑", onOk: () => loadPolicy(value) }); else loadPolicy(value);
  }
  function reloadPolicy() {
    if (policyBusy) return;
    const load = async () => { const result = await policies.refetch();
      const value = result.data?.find(item => item.libraryId === policyId);
      if (!result.isError && value) loadPolicy(value); };
    if (policyDirty) modal.confirm({ title: "放弃当前修改并载入最新设置？", zIndex: 1800,
      okText: "放弃并载入", cancelText: "保留修改", onOk: load }); else void load();
  }
  const todos = useQuery({
    queryKey: ["governance-todos", state, page],
    queryFn: ({ signal }) => api<TodoPage>(
      `/governance-todos?state=${state}&page=${page}&size=20`, { signal },
    ),
    refetchInterval: 5000,
    refetchOnWindowFocus: "always",
    gcTime: 0,
    retry: false,
  });
  // A failed refresh must not keep showing titles from an earlier authorization.
  const data = todos.isError ? undefined : todos.data;
  useEffect(() => {
    if (data && page > 0 && page * 20 >= data.total)
      setPage(Math.max(0, Math.ceil(data.total / 20) - 1));
  }, [data, page]);
  async function acknowledge(todo: GovernanceTodo) {
    setBusy(todo.documentId);
    try {
      await api(`/governance-todos/${todo.documentId}/acknowledge`, json("POST", {
        expiresAt: todo.expiresAt, stage: todo.stage,
      }));
      await cache.invalidateQueries({ queryKey: ["governance-todos"] });
      message.success("已标为知悉，资料有效期保持原设置");
    } catch (error) {
      message.error((error as Error).message);
      await cache.invalidateQueries({ queryKey: ["governance-todos"] });
    } finally {
      setBusy(undefined);
    }
  }
  async function savePolicy() {
    if (!policySnapshot || !currentPolicy?.canEdit || policyBusy || policies.isError
      || currentPolicy.policyVersion !== policySnapshot.policyVersion) return;
    if (advanceDays === null || !Number.isInteger(advanceDays) || advanceDays < 0 || advanceDays > 365) {
      message.error("提前提醒天数需为0至365的整数"); return;
    }
    setPolicyBusy(true);
    try {
      await api(`/libraries/${policySnapshot.libraryId}/reminder-policy`, json("PUT", {
        enabled: policyEnabled, advanceDays, policyVersion: policySnapshot.policyVersion,
      }));
      setPolicyDirty(false);
      await Promise.all([
        cache.invalidateQueries({ queryKey: ["reminder-policies"] }),
        cache.invalidateQueries({ queryKey: ["governance-todos"] }),
      ]);
      message.success("已保存知识库提醒设置");
    } catch (error) {
      message.error((error as Error).message);
      await cache.invalidateQueries({ queryKey: ["reminder-policies"] });
    } finally { setPolicyBusy(false); }
  }
  return (
    <section className="governance-tasks" aria-label="资料有效期治理待办">
      <Alert showIcon type="info" className="content-alert"
        message="负责人到期提醒"
        description="显示你负责且有权阅读的已发布资料，按各知识库的提前天数提醒，到期后再次提醒。通过“提醒设置”调整范围，打开资料管理有效期。标为知悉只记录已查看，不会续期或重新发布资料。"
      />
      <div className="governance-toolbar">
        <Space wrap>
          <Button onClick={() => setPolicyOpen(true)}>提醒设置</Button>
          <label htmlFor="governance-state">提醒状态</label>
          <Select id="governance-state" aria-label="治理提醒状态" value={state}
            options={[{ value: "pending", label: "待知悉" }, { value: "acknowledged", label: "已知悉" }, { value: "all", label: "全部提醒" }]}
            onChange={(value) => { setState(value); setPage(0); }}
          />
          <Button icon={<ReloadOutlined aria-hidden />} loading={todos.isFetching}
            onClick={() => void todos.refetch()}>刷新提醒</Button>
        </Space>
        {data && <span className="muted" aria-live="polite">共 {data.total} 条提醒</span>}
      </div>
      {todos.isError && <Alert showIcon type="error" className="content-alert"
        message={(todos.error as Error).message}
        description="提醒暂未显示，请刷新重试；访问范围以当前权限为准。"
      />}
      <Table<GovernanceTodo> rowKey={(todo) => `${todo.documentId}:${todo.expiresAt}:${todo.stage}`}
        loading={todos.isLoading} dataSource={data?.items ?? []} scroll={{ x: 860 }}
        pagination={{ current: page + 1, pageSize: 20, total: data?.total ?? 0, showSizeChanger: false,
          onChange: (value) => setPage(value - 1), hideOnSinglePage: true }}
        locale={{ emptyText: <Empty description={todos.isError ? "请刷新后查看提醒" : state === "acknowledged" ? "暂无已知悉提醒。确认后的当前到期提醒会显示在这里。" : "当前没有符合条件的提醒。你负责的资料临近到期时会显示在这里。"} /> }}
        columns={[
          { title: "资料", key: "document", render: (_, todo) => <div className="governance-document">
            <Button type="link" onClick={() => read(todo.documentId)}>{todo.title}</Button>
            <div className="muted">{todo.libraryName}</div>
          </div> },
          { title: "到期状态", dataIndex: "stage", render: (stage, todo) => <><Tag color={stage === "EXPIRED" ? "red" : "gold"}>{stage === "EXPIRED" ? "已到期" : "即将到期"}</Tag>
            {todo.deliveredAt && <div className="muted">提醒于 {new Date(todo.deliveredAt).toLocaleString("zh-CN")}</div>}</> },
          { title: "到期时间", dataIndex: "expiresAt", render: (value: string) => <time dateTime={value}>{new Date(value).toLocaleString("zh-CN")}</time> },
          { title: "知悉状态", key: "acknowledgment", render: (_, todo) => <>
            <Tag color={todo.acknowledged ? "default" : "blue"}>{todo.acknowledged ? "已知悉" : "待知悉"}</Tag>
            {todo.acknowledgedAt && <div className="muted">{new Date(todo.acknowledgedAt).toLocaleString("zh-CN")}</div>}
          </> },
          { title: "操作", key: "actions", render: (_, todo) => <Space wrap>
            <Button onClick={() => read(todo.documentId)}>查看资料</Button>
            {!todo.acknowledged && <Button loading={busy === todo.documentId} disabled={busy !== undefined && busy !== todo.documentId}
              onClick={() => void acknowledge(todo)}>标为知悉</Button>}
          </Space> },
        ]}
      />
      <p className="governance-footnote muted">时间按本机时区展示，到期判断以服务器时间为准。列表随当前负责人和阅读权限更新；修改到期时间后，按新的到期时间生成提醒。</p>
      <Modal title="知识库提醒设置" open={policyOpen} onCancel={closePolicy} footer={null} width={640} destroyOnHidden
        closable={!policyBusy} keyboard={!policyBusy} maskClosable={!policyBusy}>
      <section className="reminder-policy-section reminder-policy-dialog-body" aria-label="知识库提醒设置">
        <div className="reminder-policy-heading">
          <Button loading={policies.isFetching} onClick={() => void policies.refetch()}>刷新提醒设置</Button></div>
        <p className="muted">设置本知识库的站内到期提醒。0天表示仅到期后提醒；关闭提醒会隐藏本库待办。调整设置不删除个人知悉记录，重新启用后，同一日期和阶段仍沿用原知悉状态。</p>
        {policies.isError ? <Alert showIcon type="error" message="提醒设置暂未显示" description="访问范围可能已变化，请刷新重试。" />
          : policies.isLoading ? <p aria-live="polite">正在读取提醒设置…</p>
          : !policyData?.length ? <Empty description="当前没有你负责的知识库，成为负责人后可在这里设置提醒。" />
          : <>
            <div className="reminder-policy-form">
              <label htmlFor="reminder-policy-library">知识库</label>
              <Select id="reminder-policy-library" aria-label="提醒设置知识库" value={policyId} disabled={policyBusy}
                options={policyData.map(item => ({ value: item.libraryId, label: item.libraryName }))}
                onChange={id => { const selected = policyData.find(item => item.libraryId === id); if (selected) selectPolicy(selected); }} />
              <label htmlFor="reminder-policy-enabled">站内提醒</label>
              <div><Switch id="reminder-policy-enabled" aria-label="开启本库到期提醒" checked={policyEnabled}
                disabled={!currentPolicy?.canEdit || policyBusy || !policySnapshot}
                onChange={value => { setPolicyEnabled(value); setPolicyDirty(true); }} />
                <span className="reminder-policy-switch-label">{policyEnabled ? "已开启" : "已关闭"}</span></div>
              <label htmlFor="reminder-policy-days">提前提醒天数</label>
              <InputNumber id="reminder-policy-days" aria-label="提前提醒天数" min={0} max={365} precision={0} value={advanceDays}
                disabled={!currentPolicy?.canEdit || policyBusy || !policySnapshot}
                onChange={value => { setAdvanceDays(value); setPolicyDirty(true); }} addonAfter="天" />
            </div>
            {currentPolicy && !currentPolicy.canEdit && <p className="muted">此知识库当前只读，恢复为活动状态后负责人可修改提醒设置。</p>}
            {policyDirty && <p className="muted">当前修改尚未保存。</p>}
            {currentPolicy && policySnapshot && currentPolicy.policyVersion !== policySnapshot.policyVersion && <Alert showIcon type="warning"
              message="提醒设置已被其他操作更新" description="当前输入尚未覆盖新设置，请重新载入后核对再保存。" />}
            <Space wrap className="reminder-policy-actions">
              <Button type="primary" loading={policyBusy} disabled={!currentPolicy?.canEdit || !policyDirty || !policySnapshot || policies.isError || currentPolicy.policyVersion !== policySnapshot.policyVersion}
                onClick={() => void savePolicy()}>保存提醒设置</Button>
              <Button disabled={!currentPolicy || policyBusy} onClick={reloadPolicy}>重新载入设置</Button>
            </Space>
          </>}
        <p className="muted reminder-policy-note">到期提醒会进入负责人的站内通知。知悉提醒不会续期或重新发布资料。</p>
      </section>
      </Modal>
    </section>
  );
}
