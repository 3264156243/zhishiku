import { useId, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Form, Input, Modal } from "antd";
import { LinkOutlined } from "@ant-design/icons";
import { api, ApiError, json } from "../api";

export default function WebCapture({ libraryId, read }: { libraryId: number; read: (id: number) => void }) {
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const notice = useId();
  const attempt = useRef<{ url: string; requestId: string } | undefined>(undefined);
  const [form] = Form.useForm<{ url: string }>();
  const cache = useQueryClient();
  const { message } = App.useApp();
  const capability = useQuery({
    queryKey: ["web-capture-capability", libraryId],
    queryFn: ({ signal }) => api<{ enabled: boolean }>(`/libraries/${libraryId}/web-captures/capability`, { signal }),
    enabled: open,
    retry: false,
    gcTime: 0,
  });
  async function capture() {
    if (submitting.current) return;
    submitting.current = true;
    try {
      const values = await form.validateFields();
      const url = values.url.trim();
      if (attempt.current?.url !== url) attempt.current = { url, requestId: crypto.randomUUID() };
      setBusy(true);
      const result = await api<{ documentId: number; replayed: boolean }>(
        `/libraries/${libraryId}/web-captures`, json("POST", attempt.current),
      );
      await cache.invalidateQueries();
      setOpen(false);
      form.resetFields();
      attempt.current = undefined;
      message.success({ key: notice, content: result.replayed ? "已找到本次采集结果" : "网页正文已保存为草稿" });
      read(result.documentId);
    } catch (error) {
      if (!(error && typeof error === "object" && "errorFields" in error)) {
        message.error({ key: notice, content: error instanceof ApiError ? error.message : "未收到采集结果，请重试本次采集" });
      }
      if (error instanceof ApiError && error.status === 409) await capability.refetch();
    } finally {
      setBusy(false);
      submitting.current = false;
    }
  }
  return <>
    <Button icon={<LinkOutlined aria-hidden />} onClick={() => setOpen(true)}>采集网页</Button>
    <Modal title="采集网页" open={open} okText="采集并保存" cancelText="取消"
      onCancel={() => { if (!busy) setOpen(false); }} closable={!busy} maskClosable={!busy}
      confirmLoading={busy} onOk={() => { void capture().catch(() => undefined); }}
      okButtonProps={{ disabled: !capability.data?.enabled || capability.isError || capability.isFetching }}>
      <p className="muted">保存白名单网页的正文快照、来源和采集时间，入库后可提交审核。</p>
      {capability.isError && <Alert type="error" showIcon message="无法读取采集配置"
        action={<Button onClick={() => { void capability.refetch(); }}>重试</Button>} />}
      {capability.isSuccess && !capability.data.enabled &&
        <Alert type="info" showIcon message="网页采集已关闭，请联系管理员配置" />}
      <Form form={form} layout="vertical" disabled={busy || capability.isError || !capability.data?.enabled}>
        <Form.Item name="url" label="网页链接" rules={[
          { required: true, message: "请输入网页链接" },
          { type: "url", message: "请输入完整的 HTTP 或 HTTPS 链接" },
          { max: 512, message: "链接最多 512 个字符" },
        ]}><Input placeholder="https://example.com/article" autoComplete="off" /></Form.Item>
      </Form>
    </Modal>
  </>;
}
