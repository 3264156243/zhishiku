import { useEffect, useState } from "react";
import {
  Alert,
  App,
  Button,
  Drawer,
  Form,
  Input,
  Select,
  Space,
  Tag,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json, type Library } from "../api";

const base = "/admin/answer-provider";
type State = {
  version: number;
  available: boolean;
  endpoints: string[];
  baseUrl: string | null;
  model: string | null;
  libraryId: number | null;
  libraryIds: number[];
  keyConfigured: boolean;
  tested: boolean;
  enabled: boolean;
};
type Fields = {
  baseUrl?: string;
  model?: string;
  libraryIds?: number[];
  apiKey?: string;
};

export default function ManagedAnswerProvider({
  onDirtyChange,
}: {
  onDirtyChange: (dirty: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const [editVersion, setEditVersion] = useState<number>();
  const [form] = Form.useForm<Fields>();
  const dirty = editVersion !== undefined;
  useEffect(() => {
    onDirtyChange(dirty);
    return () => onDirtyChange(false);
  }, [dirty, onDirtyChange]);
  const query = useQuery({
    queryKey: ["managed-answer-provider"],
    queryFn: ({ signal }) => api<State>(base, { signal }),
    enabled: open,
    gcTime: 0,
    retry: false,
  });
  const state = query.isError ? undefined : query.data;
  const libraries = useQuery({
    queryKey: ["managed-answer-libraries"],
    queryFn: ({ signal }) =>
      api<Library[]>("/libraries/manageable", { signal }),
    enabled: open && state?.available === true,
    gcTime: 0,
    retry: false,
  });
  const targets = libraries.isError
    ? []
    : (libraries.data ?? []).filter((library) => library.state === "ACTIVE");
  const selectedLibraries = targets.filter((library) =>
    state?.libraryIds.includes(library.id),
  );
  const stale = dirty && editVersion !== state?.version;
  const editable = !!state?.available && !state.enabled && !stale && !busy;
  useEffect(() => {
    if (open && state && !dirty) {
      form.setFieldsValue({
        baseUrl:
          state.baseUrl ??
          (state.endpoints.length === 1 ? state.endpoints[0] : undefined),
        model: state.model ?? "",
        libraryIds: state.libraryIds,
        apiKey: "",
      });
    }
  }, [open, state, dirty, form]);

  function close() {
    if (busy) return;
    const dismiss = () => {
      form.resetFields();
      setEditVersion(undefined);
      setOpen(false);
    };
    if (dirty)
      modal.confirm({ title: "放弃未保存的接入配置？", onOk: dismiss });
    else dismiss();
  }
  async function mutate(
    path: string,
    method: string,
    value: unknown,
    notice: string,
  ) {
    setBusy(true);
    try {
      const data = await api<State>(base + path, json(method, value));
      form.setFieldValue("apiKey", "");
      setEditVersion(undefined);
      cache.setQueryData(["managed-answer-provider"], data);
      await cache.invalidateQueries({ queryKey: ["conversation-model"] });
      message.success(notice);
    } catch (error) {
      message.error((error as Error).message);
      await query.refetch();
    } finally {
      setBusy(false);
    }
  }
  async function save() {
    if (!state || !editable) return;
    const value = await form.validateFields().catch(() => undefined);
    if (value)
      await mutate(
        "",
        "PUT",
        { ...value, version: editVersion ?? state.version },
        "模型配置已保存",
      );
  }
  function activate(enabled: boolean) {
    if (!state || busy || dirty) return;
    modal.confirm({
      title: enabled ? "启用真实模型？" : "停用真实模型？",
      content: enabled
        ? `「${selectedLibraries.map((library) => library.name).join("、")}」的问答会把当前问题和账号有权阅读的摘录发送到 ${state.baseUrl}。`
        : "停用后，新问答会使用模拟回答。",
      okText: enabled ? "确认启用" : "确认停用",
      onOk: () =>
        mutate(
          "/activation",
          "POST",
          { version: state.version, enabled },
          enabled ? "模型已启用" : "模型已停用",
        ),
    });
  }

  return (
    <>
      <Button onClick={() => setOpen(true)}>模型接入</Button>
      <Drawer
        title="模型接入"
        open={open}
        onClose={close}
        width="min(100vw, 550px)"
        maskClosable={false}
        destroyOnHidden
      >
        {query.isError && (
          <Alert
            type="error"
            message="模型接入设置无法读取"
            action={<Button onClick={() => void query.refetch()}>重试</Button>}
          />
        )}
        {query.isPending && <p role="status">正在读取模型设置</p>}
        {state && !state.available && (
          <Alert type="info" message="服务端尚未配置密钥加密和获准接口" />
        )}
        {state?.available && (
          <>
            <Space wrap style={{ marginBottom: 16 }}>
              <Tag>
                {state.enabled
                  ? "已启用"
                  : state.tested
                    ? "连接测试通过"
                    : "待测试连接"}
              </Tag>
              {state.keyConfigured && <Tag>密钥已保存</Tag>}
            </Space>
            {stale && (
              <Alert
                type="warning"
                message="配置已变化，请重新读取"
                action={
                  <Button
                    onClick={() => {
                      setEditVersion(undefined);
                      void query.refetch();
                    }}
                  >
                    重新读取
                  </Button>
                }
              />
            )}
            {libraries.isError && (
              <Alert
                type="error"
                message="知识库无法读取"
                action={
                  <Button onClick={() => void libraries.refetch()}>重试</Button>
                }
              />
            )}
            <Form
              form={form}
              layout="vertical"
              disabled={!editable}
              onValuesChange={() =>
                setEditVersion((current) => current ?? state.version)
              }
            >
              <Form.Item
                name="baseUrl"
                label="API 地址"
                rules={[{ required: true }]}
              >
                <Select
                  aria-label="API 地址"
                  options={state.endpoints.map((endpoint) => ({
                    value: endpoint,
                    label: endpoint,
                  }))}
                />
              </Form.Item>
              <Form.Item
                name="model"
                label="模型 ID"
                rules={[{ required: true, whitespace: true }]}
              >
                <Input maxLength={40} />
              </Form.Item>
              <Form.Item
                name="libraryIds"
                label="试用知识库"
                rules={[{ required: true, type: "array", min: 1 }]}
              >
                <Select
                  aria-label="试用知识库"
                  mode="multiple"
                  maxCount={100}
                  showSearch
                  optionFilterProp="label"
                  loading={libraries.isFetching}
                  options={targets.map((library) => ({
                    label: library.name,
                    value: library.id,
                  }))}
                />
              </Form.Item>
              <Form.Item
                name="apiKey"
                label="API 密钥"
                rules={[
                  {
                    required: !state.keyConfigured,
                    whitespace: !state.keyConfigured,
                  },
                ]}
                extra={
                  state.keyConfigured
                    ? "同一接口留空可沿用已保存的密钥。"
                    : "密钥保存后仅在服务端使用。"
                }
              >
                <Input.Password
                  visibilityToggle={false}
                  autoComplete="new-password"
                  maxLength={512}
                />
              </Form.Item>
            </Form>
            <Space wrap>
              {!state.enabled && (
                <>
                  <Button
                    loading={busy}
                    disabled={!editable || libraries.isError}
                    onClick={() => void save()}
                  >
                    保存接入配置
                  </Button>
                  <Button
                    disabled={dirty || !state.keyConfigured || busy}
                    onClick={() =>
                      void mutate(
                        "/test",
                        "POST",
                        { version: state.version },
                        "连接测试通过",
                      )
                    }
                  >
                    测试连接
                  </Button>
                </>
              )}
              <Button
                type={state.enabled ? "default" : "primary"}
                danger={state.enabled}
                disabled={
                  busy ||
                  dirty ||
                  (!state.enabled &&
                    (!state.tested ||
                      !selectedLibraries.length ||
                      selectedLibraries.length !== state.libraryIds.length))
                }
                onClick={() => activate(!state.enabled)}
              >
                {state.enabled ? "停用模型" : "启用模型"}
              </Button>
            </Space>
          </>
        )}
      </Drawer>
    </>
  );
}
