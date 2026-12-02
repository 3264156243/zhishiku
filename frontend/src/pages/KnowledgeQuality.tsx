import { useEffect, useState } from "react";
import {
  Alert,
  App,
  Button,
  Collapse,
  Empty,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
} from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json, type Document, type Library } from "../api";
import useDraftProtection from "../components/useDraftProtection";
import EvaluationRuns from "../components/EvaluationRuns";
import { PermissionTaskInbox } from "../components/EvaluationPermission";

type Page<T> = { items: T[]; nextBefore: number | null };
type SetRow = {
  id: number;
  name: string;
  draftVersion: number;
  latestFrozen: number;
};
type Reference = { documentId: number; version: number };
type Question = {
  position: number;
  question: string;
  scenario: string;
  expectedAnswer: string;
  evidence: Reference[];
  available: boolean;
};
type Detail = { set: SetRow; snapshot: number; questions: Question[] };
type Frozen = { version: number; frozenAt: string };
type Gap = {
  id: number;
  summary: string;
  description: string;
  status: string;
  decision: string | null;
  version: number;
  updatedAt: string;
};

const scenarios: Record<string, string> = {
  UNLABELED: "待标注",
  ANSWERABLE: "可回答",
  NO_ANSWER: "资料无答案",
  CONFLICT: "证据冲突",
  NO_LIBRARY_ACCESS: "无库访问权限",
  DOCUMENT_RESTRICTED: "证据受文档白名单限制",
};
const statuses: Record<string, string> = {
  OPEN: "待处理",
  RESOLVED: "已解决",
  DISMISSED: "已驳回",
  WITHDRAWN: "已撤回",
};

export default function KnowledgeQuality({
  libraries,
  admin,
  onDirtyChange,
}: {
  libraries: Library[];
  admin: boolean;
  onDirtyChange: (dirty: boolean) => void;
}) {
  const [selected, setSelected] = useState<number>();
  const [dirty, setDirty] = useState(false);
  useDraftProtection(dirty, onDirtyChange);
  const library =
    libraries.find((x) => x.id === selected) ??
    (selected === undefined ? libraries[0] : undefined);
  return (
    <section aria-label="知识质量">
      <Space wrap style={{ marginBottom: 12 }}>
        <Select
          aria-label="质量管理知识库"
          style={{ width: "min(70vw, 320px)" }}
          showSearch
          optionFilterProp="label"
          placeholder="选择知识库"
          value={library?.id}
          disabled={dirty}
          options={libraries.map((x) => ({ value: x.id, label: x.name }))}
          onChange={setSelected}
        />
        <PermissionTaskInbox />
      </Space>
      {!library ? (
        <Empty description="请选择当前可阅读的知识库" />
      ) : (
        <LibraryQuality
          key={library.id}
          library={library}
          manager={
            admin ||
            library.memberRole === "OWNER" ||
            (library.permissions?.includes("MANAGE") ?? false)
          }
          setDirty={setDirty}
        />
      )}
    </section>
  );
}

function LibraryQuality({
  library,
  manager,
  setDirty,
}: {
  library: Library;
  manager: boolean;
  setDirty: (dirty: boolean) => void;
}) {
  const [tab, setTab] = useState(manager ? "sets" : "mine");
  const [selectedSet, setSelectedSet] = useState<number>();
  const [snapshot, setSnapshot] = useState(0);
  const [cursors, setCursors] = useState<(number | undefined)[]>([undefined]);
  const [revisionCursor, setRevisionCursor] = useState<number>();
  const [editor, setEditor] = useState<
    | { kind: "set" }
    | {
        kind: "question";
        position: number;
        version: number;
        editingVisible: boolean;
      }
    | { kind: "gap"; requestId: string }
    | { kind: "decision"; gap: Gap; status: string }
  >();
  const [editingDirty, setEditingDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm();
  const scenario = Form.useWatch("scenario", form);
  const { modal, message } = App.useApp();
  const cache = useQueryClient();
  const root = `/libraries/${library.id}`;
  const editable = library.state === "ACTIVE";
  const activeTab = !manager && tab !== "mine" ? "mine" : tab;
  const isSets = activeTab === "sets";
  const before = cursors.at(-1);
  const setsUrl = `${root}/evaluation-sets`;
  const thisSet = `${setsUrl}/${selectedSet}`;
  const sets = useQuery({
    queryKey: ["quality", setsUrl, before],
    queryFn: ({ signal }) =>
      api<Page<SetRow>>(setsUrl + (before ? `?before=${before}` : ""), {
        signal,
      }),
    enabled: isSets,
    gcTime: 0,
  });
  const detailQuery = useQuery({
    queryKey: ["quality", thisSet, snapshot],
    queryFn: ({ signal }) =>
      api<Detail>(`${thisSet}?snapshot=${snapshot}`, { signal }),
    enabled: isSets && selectedSet !== undefined,
    gcTime: 0,
    refetchInterval: 5000,
  });
  const history = useQuery({
    queryKey: ["quality", thisSet, "versions", revisionCursor],
    queryFn: ({ signal }) =>
      api<Page<Frozen>>(
        `${thisSet}/versions${revisionCursor ? `?before=${revisionCursor}` : ""}`,
        { signal },
      ),
    enabled: isSets && selectedSet !== undefined,
    gcTime: 0,
  });
  const docs = useQuery({
    queryKey: ["quality-documents", library.id],
    queryFn: ({ signal }) => api<Document[]>(`${root}/documents`, { signal }),
    enabled: isSets && editor?.kind === "question",
    gcTime: 0,
  });
  const gapUrl = `${root}/knowledge-gaps`;
  const gaps = useQuery({
    queryKey: ["quality", gapUrl, activeTab, before],
    queryFn: ({ signal }) =>
      api<Page<Gap>>(
        `${gapUrl}?inbox=${activeTab === "inbox"}${before ? `&before=${before}` : ""}`,
        { signal },
      ),
    enabled: !isSets,
    gcTime: 0,
    refetchInterval: 5000,
  });
  const lists = isSets ? sets : gaps;
  const page = lists.isError ? undefined : lists.data;
  const detail = detailQuery.isError ? undefined : detailQuery.data;
  const editorUnavailable =
    editor &&
    editor.kind !== "gap" &&
    (!manager ||
      (editor.kind === "question" &&
        (detailQuery.isError ||
          (editor.editingVisible &&
            !detail?.questions.find((q) => q.position === editor.position)
              ?.available))) ||
      (editor.kind === "decision" && gaps.isError));
  useEffect(() => () => setDirty(false), [setDirty]);
  useEffect(() => {
    if (!editorUnavailable) return;
    setEditor(undefined);
    setEditingDirty(false);
    setDirty(false);
    form.resetFields();
    message.warning("当前记录无法继续编辑，请刷新后再操作。");
  }, [editorUnavailable, form, message, setDirty]);
  const needsEvidence = scenario === "ANSWERABLE" || scenario === "CONFLICT";
  const nextPosition =
    detail &&
    Array.from({ length: 100 }, (_, i) => i + 1).find(
      (i) => !detail.questions.some((q) => q.position === i),
    );
  const documentOptions = (docs.isError ? [] : (docs.data ?? []))
    .filter((d) => d.status === "PUBLISHED" && d.parseState === "READY")
    .map((d) => ({ value: `${d.id}:${d.version}`, label: d.title }));

  function markDirty(value: boolean) {
    setEditingDirty(value);
    setDirty(value);
  }
  function close() {
    setEditor(undefined);
    markDirty(false);
    form.resetFields();
  }
  function open(
    value: NonNullable<typeof editor>,
    fields: Record<string, unknown> = {},
  ) {
    form.resetFields();
    form.setFieldsValue(fields);
    setEditor(value);
    markDirty(false);
  }
  async function save(
    action: () => Promise<unknown>,
    notify: string,
    shouldClose = true,
  ) {
    setBusy(true);
    try {
      await action();
      if (shouldClose) close();
      await cache.invalidateQueries({ queryKey: ["quality"] });
      message.success(notify);
    } catch (error) {
      message.error((error as Error).message);
      void cache.invalidateQueries({ queryKey: ["quality"] });
    } finally {
      setBusy(false);
    }
  }
  function editQuestion(position: number, existing?: Question) {
    if (!detail) return;
    open(
      {
        kind: "question",
        position,
        version: detail.set.draftVersion,
        editingVisible: !!existing?.available,
      },
      {
        question: existing?.available ? existing.question : "",
        scenario: existing?.scenario ?? "UNLABELED",
        expectedAnswer: existing?.expectedAnswer ?? "",
        evidence:
          existing?.evidence.map((ref) => `${ref.documentId}:${ref.version}`) ??
          [],
      },
    );
  }
  async function submit() {
    let fields;
    try {
      fields = await form.validateFields();
    } catch {
      return;
    }
    if (!editor) return;
    if (editor.kind === "set")
      await save(async () => {
        const result = await api<SetRow>(
          setsUrl,
          json("POST", { name: fields.name }),
        );
        setCursors([undefined]);
        setSelectedSet(result.id);
        setSnapshot(0);
        setRevisionCursor(undefined);
      }, "评测集已创建");
    if (editor.kind === "question")
      await save(() => {
        const evidence = needsEvidence
          ? (fields.evidence as string[]).map((value) => {
              const [documentId, version] = value.split(":").map(Number);
              return { documentId, version };
            })
          : [];
        return api(
          `${thisSet}/questions/${editor.position}`,
          json("PUT", {
            version: editor.version,
            question: fields.question,
            scenario: fields.scenario,
            expectedAnswer: needsEvidence ? fields.expectedAnswer : "",
            evidence,
          }),
        );
      }, "题目已保存");
    if (editor.kind === "gap")
      await save(
        () =>
          api(
            gapUrl,
            json("POST", {
              requestId: editor.requestId,
              summary: fields.summary,
              description: fields.description,
            }),
          ),
        "缺口已提交",
      );
    if (editor.kind === "decision")
      await save(
        () =>
          api(
            `${gapUrl}/${editor.gap.id}/transition`,
            json("POST", {
              version: editor.gap.version,
              status: editor.status,
              decision: fields.decision,
            }),
          ),
        "处理结果已保存",
      );
  }

  return (
    <>
      <Tabs
        activeKey={activeTab}
        onChange={(value) => {
          setTab(value);
          setCursors([undefined]);
        }}
        items={[
          ...(manager ? [{ key: "sets", label: "标准问答评测集" }] : []),
          { key: "mine", label: "我的知识缺口" },
          ...(manager ? [{ key: "inbox", label: "缺口处理" }] : []),
        ]}
      />
      {!editable && <Alert type="info" message="归档知识库仅支持查看" />}
      {lists.isError && (
        <Alert
          type="error"
          message="列表加载失败"
          action={<Button onClick={() => void lists.refetch()}>重试</Button>}
        />
      )}
      {isSets ? (
        <>
          <Space wrap style={{ marginBottom: 12 }}>
            <Select
              aria-label="选择评测集"
              placeholder="选择评测集"
              style={{ minWidth: 180 }}
              value={selectedSet}
              disabled={sets.isError}
              options={(sets.isError ? [] : (sets.data?.items ?? [])).map(
                (row) => ({ value: row.id, label: row.name }),
              )}
              onChange={(value) => {
                setSelectedSet(value);
                setSnapshot(0);
                setRevisionCursor(undefined);
              }}
            />
            {editable && (
              <Button type="primary" onClick={() => open({ kind: "set" })}>
                新建评测集
              </Button>
            )}
          </Space>
          {detailQuery.isError && (
            <Alert
              type="error"
              message="评测集内容当前不可用"
              action={
                <Button onClick={() => void detailQuery.refetch()}>重试</Button>
              }
            />
          )}
          {!selectedSet && !sets.isFetching && !sets.isError && (
            <Empty description="请选择或新建评测集" />
          )}
          {detail && (
            <>
              <Space wrap style={{ display: "flex", marginBottom: 16 }}>
                <Select
                  aria-label="评测集版本"
                  style={{ minWidth: 125 }}
                  value={snapshot}
                  onChange={setSnapshot}
                  options={[
                    { label: "草稿", value: 0 },
                    ...(history.isError ? [] : (history.data?.items ?? [])).map(
                      (v) => ({
                        value: v.version,
                        label: `冻结版 V${v.version}`,
                      }),
                    ),
                  ]}
                />
                {history.data?.nextBefore && (
                  <Button
                    onClick={() => setRevisionCursor(history.data!.nextBefore!)}
                  >
                    更早版本
                  </Button>
                )}
                {revisionCursor && (
                  <Button onClick={() => setRevisionCursor(undefined)}>
                    最新版本
                  </Button>
                )}
                {editable && snapshot === 0 && (
                  <>
                    <Button
                      disabled={!nextPosition}
                      onClick={() => nextPosition && editQuestion(nextPosition)}
                    >
                      添加题目
                    </Button>
                    <Button
                      disabled={busy || !detail.questions.length}
                      onClick={() =>
                        modal.confirm({
                          title: "冻结当前评测集？",
                          content:
                            "冻结版保存这次题目、场景和证据版本，后续编辑写入草稿。",
                          onOk: () =>
                            save(
                              async () => {
                                const frozen = await api<Frozen>(
                                  `${thisSet}/freeze`,
                                  json("POST", {
                                    version: detail.set.draftVersion,
                                  }),
                                );
                                setSnapshot(frozen.version);
                                setRevisionCursor(undefined);
                              },
                              "版本已冻结",
                              false,
                            ),
                        })
                      }
                    >
                      冻结当前草稿
                    </Button>
                  </>
                )}
              </Space>
              {snapshot > 0 && (
                <Collapse
                  key={`${thisSet}:${snapshot}`}
                  destroyOnHidden
                  style={{ marginBottom: 16 }}
                  items={[
                    {
                      key: "retrieval",
                      label: "检索评测",
                      children: (
                        <EvaluationRuns
                          url={`${thisSet}/runs`}
                          snapshot={snapshot}
                          editable={editable}
                          questions={detail.questions}
                          onDirtyChange={setDirty}
                        />
                      ),
                    },
                  ]}
                />
              )}
              <Table
                rowKey="position"
                size="small"
                dataSource={detail.questions}
                scroll={{ x: 670 }}
                columns={[
                  { title: "题号", dataIndex: "position", width: 64 },
                  {
                    title: "题目",
                    render: (_, q) =>
                      q.available ? (
                        <details>
                          <summary>{q.question}</summary>
                          {q.expectedAnswer && (
                            <p
                              style={{
                                whiteSpace: "pre-wrap",
                                overflowWrap: "anywhere",
                              }}
                            >
                              {q.expectedAnswer}
                            </p>
                          )}
                          {q.evidence.length > 0 && (
                            <p className="muted">
                              {q.evidence
                                .map(
                                  (ref) =>
                                    `资料 #${ref.documentId} · 版本 ${ref.version}`,
                                )
                                .join("、")}
                            </p>
                          )}
                        </details>
                      ) : (
                        "证据权限或版本已变化"
                      ),
                  },
                  {
                    title: "标注场景",
                    render: (_, q) =>
                      q.available ? <Tag>{scenarios[q.scenario]}</Tag> : "—",
                  },
                  ...(editable && snapshot === 0
                    ? [
                        {
                          title: "操作",
                          render: (_: unknown, q: Question) => (
                            <Space wrap>
                              <Button
                                size="small"
                                onClick={() => editQuestion(q.position, q)}
                              >
                                {q.available ? "编辑题目" : "重新标注"}
                              </Button>
                              <Button
                                size="small"
                                danger
                                onClick={() =>
                                  modal.confirm({
                                    title: "删除此草稿题？",
                                    onOk: () =>
                                      save(
                                        () =>
                                          api(
                                            `${thisSet}/questions/${q.position}?version=${detail.set.draftVersion}`,
                                            { method: "DELETE" },
                                          ),
                                        "草稿题已删除",
                                        false,
                                      ),
                                  })
                                }
                              >
                                删除题目
                              </Button>
                            </Space>
                          ),
                        },
                      ]
                    : []),
                ]}
              />
            </>
          )}
        </>
      ) : (
        <>
          {activeTab === "mine" && editable && (
            <Button
              type="primary"
              style={{ marginBottom: 12 }}
              onClick={() =>
                open({ kind: "gap", requestId: crypto.randomUUID() })
              }
            >
              提交知识缺口
            </Button>
          )}
          {!gaps.isError && (
            <Table<Gap>
              size="small"
              rowKey="id"
              dataSource={gaps.data?.items ?? []}
              loading={gaps.isFetching}
              pagination={false}
              tableLayout="fixed"
              columns={[
                {
                  title: "缺口",
                  render: (_, gap) => (
                    <details>
                      <summary style={{ overflowWrap: "anywhere" }}>
                        {gap.summary}
                      </summary>
                      <p
                        style={{
                          whiteSpace: "pre-wrap",
                          overflowWrap: "anywhere",
                        }}
                      >
                        {gap.description}
                      </p>
                      {gap.decision && <p>处理说明：{gap.decision}</p>}
                    </details>
                  ),
                },
                {
                  title: "状态",
                  width: 80,
                  render: (_, gap) => <Tag>{statuses[gap.status]}</Tag>,
                },
                {
                  title: "操作",
                  width: 110,
                  render: (_, gap) =>
                    gap.status === "OPEN" &&
                    editable &&
                    (activeTab === "mine" ? (
                      <Button
                        size="small"
                        onClick={() =>
                          modal.confirm({
                            title: "撤回这条知识缺口？",
                            onOk: () =>
                              save(
                                () =>
                                  api(
                                    `${gapUrl}/${gap.id}/transition`,
                                    json("POST", {
                                      version: gap.version,
                                      status: "WITHDRAWN",
                                    }),
                                  ),
                                "缺口已撤回",
                                false,
                              ),
                          })
                        }
                      >
                        撤回缺口
                      </Button>
                    ) : (
                      <Space wrap>
                        <Button
                          size="small"
                          onClick={() =>
                            open({ kind: "decision", gap, status: "RESOLVED" })
                          }
                        >
                          标记已解决
                        </Button>
                        <Button
                          size="small"
                          onClick={() =>
                            open({ kind: "decision", gap, status: "DISMISSED" })
                          }
                        >
                          驳回缺口
                        </Button>
                      </Space>
                    )),
                },
              ]}
            />
          )}
        </>
      )}
      <Space style={{ marginTop: 12 }}>
        <Button
          disabled={cursors.length <= 1}
          onClick={() => setCursors((values) => values.slice(0, -1))}
        >
          上一页
        </Button>
        <Button
          disabled={!page?.nextBefore}
          onClick={() => setCursors((values) => [...values, page!.nextBefore!])}
        >
          下一页
        </Button>
      </Space>
      <Modal
        open={!!editor && !editorUnavailable}
        title={
          editor?.kind === "question"
            ? "标注评测题"
            : editor?.kind === "gap"
              ? "提交知识缺口"
              : editor?.kind === "decision"
                ? "填写处理说明"
                : "新建评测集"
        }
        okText="保存"
        okButtonProps={{
          "aria-label": "保存质量记录",
          disabled:
            !editable ||
            (editor?.kind !== "gap" &&
              editor?.kind !== "question" &&
              !manager) ||
            (editor?.kind === "question" && (!manager || detailQuery.isError)),
        }}
        confirmLoading={busy}
        onOk={() => void submit()}
        maskClosable={false}
        onCancel={() => {
          if (busy) return;
          if (editingDirty)
            modal.confirm({ title: "放弃未保存的内容？", onOk: close });
          else close();
        }}
      >
        <Form
          form={form}
          layout="vertical"
          onValuesChange={() => markDirty(true)}
        >
          {editor?.kind === "set" && (
            <Form.Item
              name="name"
              label="评测集名称"
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={100} />
            </Form.Item>
          )}
          {editor?.kind === "question" && (
            <>
              <Form.Item
                name="question"
                label="问题"
                rules={[{ required: true, whitespace: true }]}
              >
                <Input.TextArea maxLength={256} rows={2} />
              </Form.Item>
              <Form.Item
                name="scenario"
                label="标注场景"
                rules={[{ required: true }]}
              >
                <Select
                  aria-label="标注场景"
                  options={Object.entries(scenarios).map(([value, label]) => ({
                    value,
                    label,
                  }))}
                />
              </Form.Item>
              {needsEvidence && (
                <>
                  <Form.Item
                    name="expectedAnswer"
                    label="可接受答案"
                    rules={[{ required: true, whitespace: true }]}
                  >
                    <Input.TextArea maxLength={2000} rows={4} />
                  </Form.Item>
                  <Form.Item
                    name="evidence"
                    label="标准证据"
                    rules={[
                      {
                        type: "array",
                        required: true,
                        min: scenario === "CONFLICT" ? 2 : 1,
                      },
                    ]}
                  >
                    <Select
                      aria-label="标准证据"
                      mode="multiple"
                      maxCount={5}
                      loading={docs.isFetching}
                      disabled={docs.isError}
                      optionFilterProp="label"
                      options={documentOptions}
                    />
                  </Form.Item>
                  {docs.isError && (
                    <Alert
                      type="warning"
                      message="标准证据列表无法读取"
                      action={
                        <Button onClick={() => void docs.refetch()}>
                          重试
                        </Button>
                      }
                    />
                  )}
                </>
              )}
            </>
          )}
          {editor?.kind === "gap" && (
            <>
              <p className="muted">
                描述希望库维护者补充的内容。提交前请移除个人身份信息、密码和私密会话内容。
              </p>
              <Form.Item
                name="summary"
                label="缺口标题"
                rules={[{ required: true, whitespace: true }]}
              >
                <Input maxLength={100} />
              </Form.Item>
              <Form.Item
                name="description"
                label="需要补充什么"
                rules={[{ required: true, whitespace: true }]}
              >
                <Input.TextArea maxLength={1000} rows={5} />
              </Form.Item>
            </>
          )}
          {editor?.kind === "decision" && (
            <Form.Item
              name="decision"
              label="处理说明"
              rules={[{ required: true, whitespace: true }]}
            >
              <Input.TextArea maxLength={500} rows={4} />
            </Form.Item>
          )}
        </Form>
      </Modal>
    </>
  );
}
