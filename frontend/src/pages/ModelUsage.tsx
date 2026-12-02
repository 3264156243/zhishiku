import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Form,
  Input,
  List,
  Select,
  Space,
  Spin,
  Tag,
} from "antd";
import { api } from "../api";
import "./ModelUsage.css";
import ModelQuota from "../components/ModelQuota";

type Entry = {
  id: number;
  requestId: string;
  userId: number;
  libraryId: number;
  task: string;
  stage?: "GENERATION" | "QUERY_REWRITE";
  engine: string;
  simulated: boolean;
  state: string;
  inputTokens: string | null;
  outputTokens: string | null;
  providerRequestId: string | null;
  promptRevision: number | null;
  configurationRevision: number | null;
  createdAt: string;
  finishedAt: string | null;
};
type Summary = {
  calls: number;
  simulatedCalls: number;
  providerCalls: number;
  succeeded: number;
  failed: number;
  pending: number;
  reportedCalls: number;
  unreportedProviderCalls: number;
  inputTokens: string | null;
  outputTokens: string | null;
};
type Page = { summary: Summary; items: Entry[]; nextBefore: number | null };
type Filters = {
  from: string;
  until: string;
  userId?: string;
  libraryId?: string;
  task?: string;
  state?: string;
  mode?: string;
};
const stateLabels: Record<string, string> = {
  PENDING: "处理中／待核对",
  SUCCEEDED: "调用成功",
  FAILED: "调用失败",
};
const token = (value: string | null) => (value === null ? "未知" : value);
function date(value: Date) {
  return `${value.getFullYear()}-${String(value.getMonth() + 1).padStart(2, "0")}-${String(value.getDate()).padStart(2, "0")}`;
}
function initial(): Filters {
  const until = new Date();
  until.setDate(until.getDate() + 1);
  const from = new Date();
  from.setDate(from.getDate() - 29);
  return { from: date(from), until: date(until) };
}

export default function ModelUsage() {
  const [filters, setFilters] = useState<Filters>(initial);
  const [before, setBefore] = useState<number>();
  const [form] = Form.useForm<Filters>();
  const query = useQuery({
    queryKey: ["model-usage", filters, before],
    queryFn: ({ signal }) => {
      const params = new URLSearchParams({
        from: new Date(`${filters.from}T00:00:00`).toISOString(),
        until: new Date(`${filters.until}T00:00:00`).toISOString(),
        size: "10",
      });
      for (const key of [
        "userId",
        "libraryId",
        "task",
        "state",
        "mode",
      ] as const) {
        if (filters[key]) params.set(key, filters[key]!);
      }
      if (before) params.set("before", String(before));
      return api<Page>(`/admin/model-usage?${params}`, { signal });
    },
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const summary = query.data?.summary;
  return (
    <div className="model-usage-page">
      <Alert
        type="info"
        showIcon
        message="模型调用与用量"
        description="Token 数量按提供方实际回执统计，模拟调用和未知用量单独列出。账号配额按自然月生效。"
      />
      <ModelQuota />
      <Form
        name="model-usage-filter"
        form={form}
        layout="vertical"
        initialValues={filters}
        className="model-usage-filters"
        onFinish={(values) => {
          setFilters(values);
          setBefore(undefined);
        }}
      >
        <Form.Item
          name="from"
          label="开始日期"
          rules={[{ required: true, message: "请选择开始日期" }]}
        >
          <Input type="date" />
        </Form.Item>
        <Form.Item
          name="until"
          label="截至日期（不含）"
          rules={[
            { required: true, message: "请选择截至日期" },
            {
              validator: (_, value) =>
                value && value <= form.getFieldValue("from")
                  ? Promise.reject(new Error("截至日期需晚于开始日期"))
                  : Promise.resolve(),
            },
          ]}
        >
          <Input type="date" />
        </Form.Item>
        <Form.Item
          name="userId"
          label="账号 ID"
          rules={[
            { pattern: /^[1-9]\d{0,18}$/, message: "请输入有效的正整数 ID" },
          ]}
        >
          <Input inputMode="numeric" placeholder="全部账号" allowClear />
        </Form.Item>
        <Form.Item
          name="libraryId"
          label="知识库 ID"
          rules={[
            { pattern: /^[1-9]\d{0,18}$/, message: "请输入有效的正整数 ID" },
          ]}
        >
          <Input inputMode="numeric" placeholder="全部知识库" allowClear />
        </Form.Item>
        <Form.Item name="task" label="任务">
          <Select
            allowClear
            placeholder="全部任务"
            options={[{ value: "ANSWER", label: "知识问答" }]}
          />
        </Form.Item>
        <Form.Item name="state" label="调用状态">
          <Select
            allowClear
            placeholder="全部状态"
            options={Object.entries(stateLabels).map(([value, label]) => ({
              value,
              label,
            }))}
          />
        </Form.Item>
        <Form.Item name="mode" label="调用类型">
          <Select
            allowClear
            placeholder="全部类型"
            options={[
              { value: "SIMULATED", label: "模拟调用" },
              { value: "PROVIDER", label: "提供方调用" },
            ]}
          />
        </Form.Item>
        <Button type="primary" htmlType="submit">
          筛选调用记录
        </Button>
      </Form>
      <p className="muted">
        日期按本机时区筛选，范围最多 366 天。统计汇总当前全部筛选结果，明细每页
        10 条。
      </p>
      {query.isError ? (
        <Alert
          type="error"
          showIcon
          message="用量读取失败，旧记录已隐藏"
          description={(query.error as Error).message}
          action={
            <Button onClick={() => void query.refetch()}>重试读取用量</Button>
          }
        />
      ) : !summary ? (
        <Spin aria-label="正在读取用量" />
      ) : (
        <>
          <dl className="model-usage-summary" aria-label="模型用量汇总">
            <div>
              <dt>调用总数</dt>
              <dd>{summary.calls}</dd>
            </div>
            <div>
              <dt>模拟调用</dt>
              <dd>{summary.simulatedCalls}</dd>
            </div>
            <div>
              <dt>提供方调用</dt>
              <dd>{summary.providerCalls}</dd>
            </div>
            <div>
              <dt>成功／失败／待核对</dt>
              <dd>
                {summary.succeeded} / {summary.failed} / {summary.pending}
              </dd>
            </div>
            <div>
              <dt>已回执输入 Token</dt>
              <dd>{token(summary.inputTokens)}</dd>
            </div>
            <div>
              <dt>已回执输出 Token</dt>
              <dd>{token(summary.outputTokens)}</dd>
            </div>
            <div>
              <dt>有用量回执的调用</dt>
              <dd>{summary.reportedCalls}</dd>
            </div>
            <div>
              <dt>提供方用量未知</dt>
              <dd>{summary.unreportedProviderCalls}</dd>
            </div>
          </dl>
          <List
            className="model-usage-records"
            dataSource={query.data?.items ?? []}
            locale={{ emptyText: "当前筛选范围没有调用记录" }}
            renderItem={(item) => (
              <List.Item key={item.id}>
                <article>
                  <Space wrap>
                    <Tag
                      color={
                        item.state === "FAILED"
                          ? "red"
                          : item.state === "PENDING"
                            ? "gold"
                            : "green"
                      }
                    >
                      {stateLabels[item.state]}
                    </Tag>
                    <Tag>{item.simulated ? "模拟调用" : "提供方调用"}</Tag>
                    <strong>{item.stage === "QUERY_REWRITE" ? "理解问题" : "生成回答"}</strong>
                    <span>{item.engine}</span>
                  </Space>
                  <p>
                    账号 {item.userId} · 知识库 {item.libraryId} ·{" "}
                    {new Date(item.createdAt).toLocaleString()}
                  </p>
                  <p>
                    输入 Token {token(item.inputTokens)} · 输出 Token{" "}
                    {token(item.outputTokens)}
                  </p>
                  <p>
                    提示词版本 {item.promptRevision ?? "未知"} · 检索配置版本{" "}
                    {item.configurationRevision ?? "内置"}
                  </p>
                  <p className="muted">请求标识 {item.requestId}</p>
                  {item.providerRequestId && (
                    <p className="muted">
                      提供方请求标识 {item.providerRequestId}
                    </p>
                  )}
                  {item.state === "PENDING" && (
                    <p className="muted">
                      调用结果尚未确认，需结合服务运行情况核对。
                    </p>
                  )}
                </article>
              </List.Item>
            )}
          />
          <Space wrap>
            <Button disabled={!before} onClick={() => setBefore(undefined)}>
              最新调用
            </Button>
            <Button
              disabled={!query.data?.nextBefore}
              onClick={() => setBefore(query.data?.nextBefore ?? undefined)}
            >
              更早调用
            </Button>
            <Button
              onClick={() => void query.refetch()}
              loading={query.isFetching}
            >
              刷新用量
            </Button>
          </Space>
        </>
      )}
    </div>
  );
}
