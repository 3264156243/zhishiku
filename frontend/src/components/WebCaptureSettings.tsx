import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Form, Input, Space, Switch } from "antd";
import { api, ApiError, json } from "../api";

interface Configuration {
  version: number;
  enabled: boolean;
  deploymentEnabled: boolean;
  configured: boolean;
  allowedHosts: string[];
  updatedBy: string | null;
  updatedAt: string | null;
}
export default function WebCaptureSettings() {
  const [open, setOpen] = useState(false);
  const [editing, setEditing] = useState<Configuration>();
  const [busy, setBusy] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [conflict, setConflict] = useState(false);
  const [form] = Form.useForm<{ enabled: boolean; hosts: string }>();
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const query = useQuery({
    queryKey: ["web-capture-settings"],
    queryFn: ({ signal }) => api<Configuration>("/admin/web-capture-configuration", { signal }),
    enabled: open,
    retry: false,
    gcTime: 0,
  });
  function load(value: Configuration) {
    form.setFieldsValue({ enabled: value.enabled, hosts: value.allowedHosts.join("\n") });
    setEditing(value);
    setDirty(false);
    setConflict(false);
  }
  async function reload() {
    const result = await query.refetch();
    if (result.data && !result.isError) load(result.data);
  }
  async function start() {
    setEditing(undefined);
    setDirty(false);
    setConflict(false);
    setOpen(true);
    await reload();
  }
  function close() {
    if (busy) return;
    if (dirty) modal.confirm({
      title: "放弃未保存的网页采集设置？",
      okText: "放弃修改",
      cancelText: "继续编辑",
      onOk: () => setOpen(false),
    });
    else setOpen(false);
  }
  async function save() {
    if (!editing) return;
    const values = await form.validateFields();
    setBusy(true);
    try {
      const result = await api<Configuration>("/admin/web-capture-configuration", json("PUT", {
        enabled: values.enabled,
        allowedHosts: values.hosts.split(/\r?\n/).map(value => value.trim()).filter(Boolean),
        version: editing.version,
      }));
      load(result);
      await cache.invalidateQueries({ queryKey: ["web-capture-capability"] });
      message.success("网页采集设置已保存");
    } catch (error) {
      if (error instanceof ApiError && error.status === 409) setConflict(true);
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return <>
    <Space className="content-alert">
      <Button onClick={() => { void start(); }}>网页采集设置</Button>
    </Space>
    <Drawer title="网页采集设置" open={open} onClose={close} width="min(560px, 100vw)"
      maskClosable={!dirty && !busy} closable={!busy} destroyOnHidden>
      <p className="muted">为企业维护允许采集的网页域名，保存后即时生效。</p>
      {query.isError && <Alert showIcon type="error" message="无法读取网页采集设置"
        action={<Button onClick={() => { void reload(); }}>重试</Button>} />}
      {editing && !query.isError && <>
        {!editing.deploymentEnabled && <Alert showIcon type="info"
          message="部署配置尚未允许网页采集" description="部署管理员开启外网采集后，可在这里启用。" />}
        {conflict && <Alert showIcon type="warning" message="设置或部署条件已变化"
          description="已保留输入，请重新读取后核对最新设置。"
          action={<Button onClick={() => { void reload(); }}>重新读取</Button>} />}
        <Form form={form} layout="vertical" disabled={busy || query.isFetching} onValuesChange={() => setDirty(true)}>
          <Form.Item label="允许网页采集" name="enabled" valuePropName="checked">
            <Switch disabled={!editing.deploymentEnabled || busy || query.isFetching} />
          </Form.Item>
          <Form.Item label="允许采集的域名" name="hosts" extra="每行一个完整域名。重定向后的域名也需要列入，最多 50 个。"
            rules={[{ validator: (_, value: string) => (value ?? "").split(/\r?\n/).filter(line => line.trim()).length <= 50
              ? Promise.resolve() : Promise.reject(new Error("最多配置 50 个域名")) }]}>
            <Input.TextArea rows={7} maxLength={12800} placeholder="docs.example.com" autoComplete="off" />
          </Form.Item>
          <p className="muted">公网地址保护继续生效。关闭或更新设置后，尚未保存的采集需要重新提交。</p>
          {editing.updatedAt && <p className="muted">
            最近更新 {new Date(editing.updatedAt).toLocaleString("zh-CN")} · {editing.updatedBy}
          </p>}
          <Button type="primary" loading={busy} disabled={!dirty || conflict || query.isFetching} onClick={() => { void save().catch(() => undefined); }}>
            保存设置
          </Button>
        </Form>
      </>}
    </Drawer>
  </>;
}
