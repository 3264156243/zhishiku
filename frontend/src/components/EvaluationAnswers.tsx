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
  Table,
} from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";

type Ratio = { numerator: number; denominator: number };
type Row = { position: number; scenario: string | null; state: string };
type Summary = {
  rows: Row[];
  correctAnswers: Ratio;
  sufficientGrounding: Ratio;
  accurateCitations: Ratio;
  correctRefusals: Ratio;
};
type Candidate = {
  id: number;
  title: string;
  engine: string;
  createdAt: string;
};
type Reference = { documentId: number; version: number };
type Turn = {
  answer: string;
  engine: string;
  evidence: (Reference & { title: string; snippet: string })[];
  prompt: { source: string; revision: number | null };
  configuration: {
    revision: number | null;
    searchMode: string | null;
    topK: number | null;
  };
};
type Grade = {
  answerGrade?: string;
  groundingGrade?: string;
  refusalCorrect?: "yes" | "no";
  citations?: string[];
  note?: string;
};
type Review = Omit<Grade, "refusalCorrect"> & {
  version: number;
  reviewedAt: string | null;
  refusalCorrect?: boolean | null;
};
type Detail = {
  row: Row;
  question: {
    question: string;
    expectedAnswer: string;
    evidence: Reference[];
  } | null;
  turn: Turn | null;
  review: Review | null;
};

const states: Record<string, string> = {
  NOT_LINKED: "待关联答案",
  NEEDS_REVIEW: "待评分",
  REVIEWED: "已评分",
  SOURCE_UNAVAILABLE: "原回答或引用不可用",
  EVIDENCE_UNAVAILABLE: "标准证据不可用",
};
const scenarios: Record<string, string> = {
  ANSWERABLE: "可回答",
  CONFLICT: "证据冲突",
  NO_ANSWER: "资料无答案",
};
const options = (entries: Record<string, string>) =>
  Object.entries(entries).map(([value, label]) => ({ value, label }));
const answerOptions = options({
  CORRECT: "正确",
  PARTIAL: "部分正确",
  INCORRECT: "错误",
});
const groundingOptions = options({
  SUFFICIENT: "充分",
  PARTIAL: "部分充分",
  INSUFFICIENT: "不足",
});
const citationOptions = options({ ACCURATE: "准确", INACCURATE: "不准确" });
const refusalOptions = options({ yes: "拒答正确", no: "拒答错误" });
const modelLabel = (engine: string) =>
  engine === "mock-v1" ? "模拟模型" : engine;
const preserveText = {
  whiteSpace: "pre-wrap",
  overflowWrap: "anywhere",
} as const;
const ratio = (value: Ratio) =>
  value.denominator ? `${value.numerator} / ${value.denominator}` : "—";

function fieldsFor(review: Review): Grade {
  return {
    answerGrade: review.answerGrade,
    groundingGrade: review.groundingGrade,
    refusalCorrect:
      typeof review.refusalCorrect === "boolean"
        ? review.refusalCorrect
          ? "yes"
          : "no"
        : undefined,
    citations: review.citations,
    note: review.note,
  };
}

export default function EvaluationAnswers({
  url,
  snapshot,
  editable,
  onDirtyChange,
}: {
  url: string;
  snapshot: number;
  editable: boolean;
  onDirtyChange: (dirty: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const [expanded, setExpanded] = useState(false);
  const [selected, setSelected] = useState<number>();
  const [candidate, setCandidate] = useState<number>();
  const [version, setVersion] = useState<number>();
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<Grade>();
  useEffect(() => () => onDirtyChange(false), [onDirtyChange]);
  const summary = useQuery({
    queryKey: ["evaluation-answers", url, snapshot],
    queryFn: ({ signal }) =>
      api<Summary>(`${url}?snapshot=${snapshot}`, { signal }),
    enabled: expanded,
    gcTime: 0,
    refetchInterval: expanded ? 10000 : false,
  });
  const path = `${url}/${selected}`;
  const detail = useQuery({
    queryKey: ["evaluation-answer", path, snapshot],
    queryFn: ({ signal }) =>
      api<Detail>(`${path}?snapshot=${snapshot}`, { signal }),
    enabled: selected !== undefined,
    gcTime: 0,
    refetchInterval: 5000,
  });
  const current = detail.isError || summary.isError ? undefined : detail.data;
  const canAttach = editable && current?.row.state === "NOT_LINKED";
  const candidates = useQuery({
    queryKey: ["evaluation-answer-candidates", path, snapshot],
    queryFn: ({ signal }) =>
      api<Candidate[]>(`${path}/candidates?snapshot=${snapshot}`, { signal }),
    enabled: canAttach,
    gcTime: 0,
  });
  const results = summary.isError ? undefined : summary.data;
  const editing = version !== undefined;
  const stale = editing && current?.review?.version !== version;
  const refusal = current?.row.scenario === "NO_ANSWER";
  const noCitations = current?.turn?.evidence.length === 0;
  const storedReview = current?.review;
  useEffect(() => {
    if (!editing && storedReview?.reviewedAt)
      form.setFieldsValue(fieldsFor(storedReview));
  }, [editing, form, storedReview]);

  function markDirty(value: boolean) {
    setDirty(value);
    onDirtyChange(value);
  }
  function close() {
    if (busy) return;
    const reset = () => {
      setSelected(undefined);
      setCandidate(undefined);
      setVersion(undefined);
      markDirty(false);
    };
    if (dirty) modal.confirm({ title: "放弃未保存的评分？", onOk: reset });
    else reset();
  }

  async function mutate(
    target: string,
    method: string,
    payload: unknown,
    done: string,
  ) {
    setBusy(true);
    try {
      await api(target, json(method, payload));
      setVersion(undefined);
      markDirty(false);
      message.success(done);
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      await Promise.all([summary.refetch(), detail.refetch()]);
      setBusy(false);
    }
  }

  async function grade() {
    if (version === undefined || stale || !editable || busy || !current?.turn)
      return;
    const fields = await form.validateFields().catch(() => undefined);
    if (fields)
      await mutate(
        `${path}/review`,
        "PUT",
        {
          ...fields,
          snapshot,
          version,
          citations: fields.citations ?? [],
          refusalCorrect:
            fields.refusalCorrect === undefined
              ? undefined
              : fields.refusalCorrect === "yes",
        },
        "已保存人工评分",
      );
  }

  function startReview(review: Review) {
    form.setFieldsValue(fieldsFor(review));
    if (noCitations && !refusal)
      form.setFieldValue("groundingGrade", "INSUFFICIENT");
    setVersion(review.version);
  }

  return (
    <details onToggle={(event) => setExpanded(event.currentTarget.open)}>
      <summary>生成答案复核</summary>
      {summary.isError && (
        <Alert
          type="error"
          message="生成评测无法读取"
          action={<Button onClick={() => void summary.refetch()}>重试</Button>}
        />
      )}
      {expanded && !summary.isError && (
        <>
          {results && (
            <Space wrap style={{ marginBlock: 12 }}>
              <span>答案正确 {ratio(results.correctAnswers)}</span>
              <span>依据充分 {ratio(results.sufficientGrounding)}</span>
              <span>引用准确 {ratio(results.accurateCitations)}</span>
              <span>拒答正确 {ratio(results.correctRefusals)}</span>
            </Space>
          )}
          <Table<Row>
            size="small"
            rowKey="position"
            loading={summary.isPending}
            dataSource={results?.rows ?? []}
            scroll={{ x: 450 }}
            locale={{ emptyText: "暂无需要复核的生成题" }}
            pagination={{ pageSize: 10, hideOnSinglePage: true }}
            columns={[
              { title: "题号", dataIndex: "position", width: 65 },
              {
                title: "场景",
                render: (_, row) =>
                  row.scenario ? scenarios[row.scenario] : "—",
              },
              { title: "状态", render: (_, row) => states[row.state] },
              {
                title: "操作",
                width: 98,
                fixed: "right",
                render: (_, row) => (
                  <Button
                    size="small"
                    aria-label={`复核第 ${row.position} 题`}
                    onClick={() => setSelected(row.position)}
                  >
                    {row.state === "NOT_LINKED" && editable
                      ? "关联答案"
                      : "查看"}
                  </Button>
                ),
              },
            ]}
          />
        </>
      )}
      <Drawer
        title={`复核第 ${selected ?? ""} 题`}
        open={selected !== undefined}
        onClose={close}
        width="min(100vw, 740px)"
        maskClosable={false}
        footer={
          editable &&
          current?.turn &&
          current.review &&
          (editing ? (
            <Button
              type="primary"
              loading={busy}
              disabled={stale}
              onClick={() => void grade()}
            >
              保存人工评分
            </Button>
          ) : (
            <Button type="primary" onClick={() => startReview(current.review!)}>
              {current.review.reviewedAt ? "修改评分" : "填写评分"}
            </Button>
          ))
        }
      >
        {(detail.isError || summary.isError) && (
          <Alert
            type="error"
            message="记录当前不可用"
            action={
              <Button
                onClick={() =>
                  void Promise.all([detail.refetch(), summary.refetch()])
                }
              >
                重试
              </Button>
            }
          />
        )}
        {selected !== undefined && detail.isPending && (
          <p role="status">正在读取题目</p>
        )}
        {current?.question && (
          <>
            <h3>冻结题目</h3>
            <p style={preserveText}>{current.question.question}</p>
            {current.question.expectedAnswer && (
              <details>
                <summary>可接受答案与标准证据</summary>
                <p style={preserveText}>{current.question.expectedAnswer}</p>
                <ul>
                  {current.question.evidence.map((item) => (
                    <li key={item.documentId}>
                      资料 #{item.documentId}，版本 {item.version}
                    </li>
                  ))}
                </ul>
              </details>
            )}
          </>
        )}
        {current &&
          ["SOURCE_UNAVAILABLE", "EVIDENCE_UNAVAILABLE"].includes(
            current.row.state,
          ) && (
            <Alert
              type="info"
              message={states[current.row.state]}
              style={{ marginBlock: 16 }}
            />
          )}
        {canAttach && (
          <Space direction="vertical" style={{ width: "100%", marginTop: 16 }}>
            <p className="muted">
              先在「知识问答」选择同一知识库，用上面的题目提问，再从本人会话关联一条答案。复测其他答案时新建运行。
            </p>
            {candidates.isError ? (
              <Alert
                type="error"
                message="候选答案加载失败"
                action={
                  <Button onClick={() => void candidates.refetch()}>
                    重试
                  </Button>
                }
              />
            ) : (
              <Select
                aria-label="待关联的答案"
                placeholder="选择本人问答记录"
                loading={candidates.isFetching}
                style={{ width: "100%" }}
                value={candidate}
                onChange={setCandidate}
                notFoundContent="暂无同库同题的本人问答"
                options={(candidates.data ?? []).map((item) => ({
                  value: item.id,
                  label: `${item.title} · ${new Date(item.createdAt).toLocaleString("zh-CN")} · ${modelLabel(item.engine)}`,
                }))}
              />
            )}
            <Button
              type="primary"
              loading={busy}
              disabled={!candidate || candidates.isError}
              onClick={() =>
                void mutate(
                  path,
                  "POST",
                  { snapshot, turnId: candidate },
                  "已关联答案",
                )
              }
            >
              确认关联
            </Button>
          </Space>
        )}
        {current?.turn && current.review && (
          <>
            <h3>待复核答案</h3>
            <p className="muted">
              {current.turn.prompt.source === "NOT_CALLED"
                ? "未调用模型"
                : modelLabel(current.turn.engine)}
              {current.turn.prompt.revision !== null &&
                ` · 提示词 V${current.turn.prompt.revision}`}
              {current.turn.configuration.revision !== null &&
                ` · 检索配置 V${current.turn.configuration.revision}`}
              {current.turn.configuration.searchMode &&
                ` · ${current.turn.configuration.searchMode === "exact" ? "精确检索" : "全文检索"}`}
              {current.turn.configuration.topK &&
                ` · 前 ${current.turn.configuration.topK} 条`}
            </p>
            <p style={preserveText}>{current.turn.answer}</p>
            {stale && (
              <Alert
                type="warning"
                message="评分版本已变化，请关闭后重新打开此题"
              />
            )}
            <Form<Grade>
              key={`${selected}:${editing ? "edit" : current.review.version}`}
              form={form}
              layout="vertical"
              disabled={!editing || busy || stale}
              onValuesChange={() => markDirty(true)}
            >
              {current.turn.evidence.length > 0 && <h3>答案引用</h3>}
              {current.turn.evidence.map((item, index) => (
                <details
                  key={`${item.documentId}:${index}`}
                  open={editing}
                  style={{ marginBottom: 12 }}
                >
                  <summary>
                    引用 {index + 1} {item.title}（版本 {item.version}）
                  </summary>
                  <blockquote style={preserveText}>
                    {item.snippet || "无文字摘录"}
                  </blockquote>
                  {(editing || current.review!.reviewedAt) && (
                    <Form.Item
                      name={["citations", index]}
                      label={`引用 ${index + 1} 准确性`}
                      rules={[{ required: true }]}
                    >
                      <Select
                        aria-label={`引用 ${index + 1} 准确性`}
                        placeholder="请选择"
                        options={citationOptions}
                      />
                    </Form.Item>
                  )}
                </details>
              ))}
              {(editing || current.review.reviewedAt) && (
                <>
                  {refusal ? (
                    <Form.Item
                      name="refusalCorrect"
                      label="拒答结果"
                      rules={[{ required: true }]}
                    >
                      <Select aria-label="拒答结果" options={refusalOptions} />
                    </Form.Item>
                  ) : (
                    <>
                      <Form.Item
                        name="answerGrade"
                        label="答案正确性"
                        rules={[{ required: true }]}
                      >
                        <Select
                          aria-label="答案正确性"
                          options={answerOptions}
                        />
                      </Form.Item>
                      <Form.Item
                        name="groundingGrade"
                        label="依据充分性"
                        rules={[{ required: true }]}
                      >
                        <Select
                          aria-label="依据充分性"
                          options={
                            noCitations
                              ? groundingOptions.slice(-1)
                              : groundingOptions
                          }
                        />
                      </Form.Item>
                    </>
                  )}
                  <Form.Item name="note" label="复核备注">
                    <Input.TextArea maxLength={500} rows={2} />
                  </Form.Item>
                </>
              )}
            </Form>
          </>
        )}
      </Drawer>
    </details>
  );
}
