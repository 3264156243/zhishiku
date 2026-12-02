import { useEffect, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Empty,
  Input,
  List,
  Popconfirm,
  Radio,
  Select,
  Space,
  Tag,
} from "antd";
import { api, json } from "../api";
import "./ConversationFeedback.css";

type Feedback = {
  turnId: number;
  version: number;
  state: string;
  rating: string | null;
  issue: string | null;
  comment: string;
  updatedAt: string | null;
};
type Detail = {
  conversationVersion: number;
  current: Feedback;
  history: Feedback[];
  nextBefore: number | null;
};
const issues = [
  { value: "INCORRECT", label: "回答有误" },
  { value: "OUTDATED", label: "资料过期" },
  { value: "INCOMPLETE", label: "内容不完整" },
  { value: "IRRELEVANT", label: "与问题无关" },
  { value: "NO_EVIDENCE", label: "缺少证据" },
  { value: "OTHER", label: "其他问题" },
];
function label(f: Feedback) {
  return f.state === "WITHDRAWN"
    ? "已撤回"
    : f.rating === "HELPFUL"
      ? "有帮助"
      : "需改进";
}

export function ConversationFeedback({
  conversation,
  turn,
  available,
  readOnly,
}: {
  conversation: number;
  turn: number;
  available: boolean;
  readOnly: boolean;
}) {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  const [before, setBefore] = useState<number>();
  const [draft, setDraft] = useState<Feedback>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const detail = useQuery({
    queryKey: ["conversation-feedback", conversation, turn, before],
    queryFn: () =>
      api<Detail>(
        `/conversations/${conversation}/turns/${turn}/feedback${before ? `?before=${before}` : ""}`,
      ),
    enabled: open && available,
    refetchInterval: open && available ? 5000 : false,
    retry: false,
    gcTime: 0,
  });
  useEffect(() => {
    if (!available || detail.isError) {
      setDraft(undefined);
      setError("");
    }
  }, [available, detail.isError]);
  const current = detail.data?.current;
  const value = draft ?? current;
  const endpoint = `/conversations/${conversation}/turns/${turn}/feedback`;
  function edit(changes: Partial<Feedback>) {
    if (value) setDraft({ ...value, ...changes });
  }
  async function mutate(withdraw = false) {
    if (!value || !detail.data) return;
    setBusy(true);
    setError("");
    try {
      const body = {
        conversationVersion: detail.data.conversationVersion,
        version: value.version,
        rating: value.rating,
        issue: value.issue,
        comment: value.comment,
      };
      await api(
        withdraw ? `${endpoint}/withdraw` : endpoint,
        json(withdraw ? "POST" : "PUT", body),
      );
      setDraft(undefined);
      setBefore(undefined);
      await detail.refetch();
      message.success(withdraw ? "反馈已撤回，变更记录保留" : "反馈已保存");
    } catch (e) {
      setError((e as Error).message);
      await detail.refetch();
    } finally {
      setBusy(false);
    }
  }
  if (!available)
    return (
      <p className="feedback-unavailable">来源当前不可用，反馈内容已隐藏。</p>
    );
  return (
    <section className="conversation-feedback" aria-label="回答反馈">
      <Button aria-expanded={open} onClick={() => setOpen(!open)}>
        {open ? "收起回答反馈" : "评价回答"}
      </Button>
      {open &&
        (detail.isError ? (
          <Alert
            type="warning"
            message="反馈当前不可用，旧记录与草稿已隐藏"
            action={<Button onClick={() => detail.refetch()}>重试反馈</Button>}
          />
        ) : !value ? (
          <p role="status">正在读取反馈…</p>
        ) : (
          <>
            <p className="feedback-hint">
              仅你可查看。反馈关联当前回答，来源失权后会隐藏。
            </p>
            {current?.state !== "EMPTY" && (
              <p>
                当前反馈 <Tag>{label(current!)}</Tag>版本 {current!.version}
              </p>
            )}
            {readOnly && (
              <p className="feedback-hint">
                归档会话的反馈只读，恢复会话后可修改。
              </p>
            )}
            <div className="feedback-form">
              <Radio.Group
                aria-label="回答评价"
                value={value.rating}
                disabled={readOnly || busy}
                onChange={(e) =>
                  edit({
                    rating: e.target.value,
                    issue: e.target.value === "HELPFUL" ? "NONE" : "OTHER",
                  })
                }
              >
                <Radio.Button value="HELPFUL">有帮助</Radio.Button>
                <Radio.Button value="NOT_HELPFUL">需改进</Radio.Button>
              </Radio.Group>
              {value.rating === "NOT_HELPFUL" && (
                <label>
                  问题类型
                  <Select
                    aria-label="反馈问题类型"
                    value={value.issue ?? undefined}
                    options={issues}
                    disabled={readOnly || busy}
                    onChange={(issue) => edit({ issue })}
                  />
                </label>
              )}
              <label htmlFor={`feedback-comment-${turn}`}>
                反馈说明
                {value.rating === "NOT_HELPFUL" ? "（必填）" : "（选填）"}
              </label>
              <Input.TextArea
                id={`feedback-comment-${turn}`}
                value={value.comment}
                disabled={readOnly || busy}
                onChange={(e) => edit({ comment: e.target.value })}
                autoSize={{ minRows: 2, maxRows: 6 }}
                maxLength={4000}
                placeholder="说明具体问题或改进建议，最多2000字"
              />
              {error && (
                <Alert
                  type="error"
                  message={error}
                  action={
                    <Button
                      onClick={async () => {
                        await detail.refetch();
                        setDraft(undefined);
                        setError("");
                      }}
                    >
                      加载最新反馈
                    </Button>
                  }
                />
              )}
              <Space wrap>
                <Button
                  type="primary"
                  aria-label="提交回答反馈"
                  loading={busy}
                  disabled={
                    readOnly ||
                    busy ||
                    !value.rating ||
                    (value.rating === "NOT_HELPFUL" && !value.comment.trim())
                  }
                  onClick={() => void mutate()}
                >
                  提交反馈
                </Button>
                {current?.state === "ACTIVE" && (
                  <Popconfirm
                    title="撤回这条反馈？"
                    description="变更记录仍会保留，你可以重新评价。"
                    onConfirm={() => mutate(true)}
                  >
                    <Button disabled={readOnly || busy}>撤回反馈</Button>
                  </Popconfirm>
                )}
                {draft && (
                  <Button
                    disabled={busy}
                    onClick={() => {
                      setDraft(undefined);
                      setError("");
                    }}
                  >
                    放弃反馈修改
                  </Button>
                )}
              </Space>
            </div>
            <h4>反馈记录</h4>
            <div
              className="feedback-history"
              tabIndex={0}
              role="region"
              aria-label="反馈变更记录"
            >
              <List
                size="small"
                dataSource={detail.data?.history ?? []}
                locale={{
                  emptyText: (
                    <Empty
                      image={Empty.PRESENTED_IMAGE_SIMPLE}
                      description="暂无反馈记录"
                    />
                  ),
                }}
                renderItem={(f) => (
                  <List.Item>
                    <div>
                      <Tag>{label(f)}</Tag>
                      <span>
                        版本 {f.version} ·{" "}
                        {new Date(f.updatedAt!).toLocaleString("zh-CN")}
                      </span>
                      {f.issue && f.issue !== "NONE" && (
                        <span>
                          {" "}
                          · {issues.find((i) => i.value === f.issue)?.label}
                        </span>
                      )}
                      {f.comment && <p>{f.comment}</p>}
                    </div>
                  </List.Item>
                )}
              />
            </div>
            <Space wrap>
              {before && (
                <Button onClick={() => setBefore(undefined)}>
                  最新反馈记录
                </Button>
              )}
              {detail.data?.nextBefore && (
                <Button onClick={() => setBefore(detail.data!.nextBefore!)}>
                  查看更早反馈
                </Button>
              )}
            </Space>
          </>
        ))}
    </section>
  );
}
