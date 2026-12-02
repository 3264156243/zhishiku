import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Form,
  Input,
  InputNumber,
  Modal,
  Space,
} from "antd";
import { api, json } from "../api";

type Quota = {
  userId: number;
  version: number;
  monthlyTokens: number | null;
  maxConcurrent: number | null;
  month: string;
  timeZone: string;
  accountedTokens: string;
  unknownCalls: number;
  inFlight: number;
};

export default function ModelQuota() {
  const { modal, message } = App.useApp();
  const cache = useQueryClient();
  const [userId, setUserId] = useState<string>();
  const [editing, setEditing] = useState<Quota>();
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();
  const query = useQuery({
    queryKey: ["model-quota", userId],
    queryFn: ({ signal }) =>
      api<Quota>(`/admin/model-usage/accounts/${userId}/quota`, { signal }),
    enabled: !!userId,
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  function hasChanges() {
    return (
      !!editing &&
      ((form.getFieldValue("monthlyTokens") ?? null) !==
        editing.monthlyTokens ||
        (form.getFieldValue("maxConcurrent") ?? null) !== editing.maxConcurrent)
    );
  }
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (hasChanges() || busy) event.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [editing, form, busy]);
  function open(value: Quota) {
    form.setFieldsValue({
      monthlyTokens: value.monthlyTokens,
      maxConcurrent: value.maxConcurrent,
    });
    setEditing(value);
  }
  function close() {
    if (busy) return;
    if (hasChanges())
      modal.confirm({
        title: "放弃尚未保存的配额修改？",
        okText: "放弃修改",
        cancelText: "继续编辑",
        onOk: () => setEditing(undefined),
      });
    else setEditing(undefined);
  }
  return (
    <section className="model-quota" aria-label="账号月度配额">
      <h2>账号月度配额</h2>
      <p className="muted">
        按 Asia/Shanghai
        自然月累计，超限直接拒绝。空值表示不设置该项限制。模拟调用参与并发限制。
      </p>
      <Form
        name="model-quota-lookup"
        layout="inline"
        onFinish={(value) => setUserId(value.userId)}
      >
        <Form.Item
          name="userId"
          label="设置配额的账号 ID"
          rules={[
            { required: true, message: "请输入账号 ID" },
            { pattern: /^[1-9]\d{0,18}$/, message: "请输入正整数 ID" },
          ]}
        >
          <Input inputMode="numeric" />
        </Form.Item>
        <Button htmlType="submit" loading={query.isFetching}>
          读取账号配额
        </Button>
      </Form>
      {query.isError ? (
        <Alert
          type="error"
          showIcon
          message="账号配额读取失败"
          description={(query.error as Error).message}
          action={
            <Button onClick={() => void query.refetch()}>重试账号配额</Button>
          }
        />
      ) : (
        query.data && (
          <div className="model-quota-details">
            <p>
              账号 {query.data.userId} · {query.data.month} · 月度额度{" "}
              {query.data.monthlyTokens ?? "未设置"} Token · 并发上限{" "}
              {query.data.maxConcurrent ?? "未设置"}
            </p>
            <p>
              本月已结算及预占 {query.data.accountedTokens} Token ·
              无法计量的调用 {query.data.unknownCalls} · 当前处理中／待核对{" "}
              {query.data.inFlight}
            </p>
            <Space wrap>
              <Button onClick={() => open(query.data!)}>修改账号配额</Button>
              <Button onClick={() => void query.refetch()}>刷新账号配额</Button>
            </Space>
          </div>
        )
      )}
      <Modal
        title="修改账号月度配额"
        open={!!editing}
        onCancel={close}
        maskClosable={false}
        destroyOnHidden
        okText="保存账号配额"
        cancelText="取消"
        confirmLoading={busy}
        okButtonProps={{ disabled: query.isError }}
        onOk={() => form.submit()}
      >
        <Form
          name="model-quota-editor"
          form={form}
          layout="vertical"
          onFinish={async (value) => {
            if (!editing || busy || query.isError) return;
            setBusy(true);
            try {
              const updated = await api<Quota>(
                `/admin/model-usage/accounts/${editing.userId}/quota`,
                json("PUT", {
                  version: editing.version,
                  monthlyTokens: value.monthlyTokens ?? null,
                  maxConcurrent: value.maxConcurrent ?? null,
                }),
              );
              cache.setQueryData(["model-quota", userId], updated);
              setEditing(undefined);
              form.resetFields();
              message.success("账号配额已保存");
            } catch (error) {
              message.error((error as Error).message);
              await query.refetch();
            } finally {
              setBusy(false);
            }
          }}
        >
          {query.isError && (
            <Alert
              type="error"
              message="账号配额读取失败，旧内容已隐藏"
              action={
                <Button onClick={() => void query.refetch()}>
                  重试当前账号配额
                </Button>
              }
            />
          )}
          {!query.isError && (
            <>
              {editing &&
                query.data &&
                editing.version !== query.data.version && (
                  <Alert
                    type="warning"
                    message="配额已被其他窗口修改，请加载最新配额后重新编辑"
                    action={
                      <Button onClick={() => open(query.data!)}>
                        加载最新配额
                      </Button>
                    }
                  />
                )}
              <Form.Item
                name="monthlyTokens"
                label="每月 Token 额度"
                extra="1 至 1000000000000，留空表示不限制"
                rules={[
                  {
                    type: "integer",
                    min: 1,
                    max: 1000000000000,
                    message: "请输入范围内的整数",
                  },
                ]}
              >
                <InputNumber
                  min={1}
                  max={1000000000000}
                  precision={0}
                  disabled={busy}
                  style={{ width: "100%" }}
                />
              </Form.Item>
              <Form.Item
                name="maxConcurrent"
                label="同时处理的调用上限"
                extra="1 至 20，留空表示不限制"
                rules={[
                  {
                    type: "integer",
                    min: 1,
                    max: 20,
                    message: "请输入1至20的整数",
                  },
                ]}
              >
                <InputNumber
                  min={1}
                  max={20}
                  precision={0}
                  disabled={busy}
                  style={{ width: "100%" }}
                />
              </Form.Item>
              <p>
                Token
                预占使用模型适配器提供的可信上限。缺少回执时保留预占，实际回执到达后释放未使用额度。
              </p>
            </>
          )}
        </Form>
      </Modal>
    </section>
  );
}
