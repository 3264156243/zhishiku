import { useState } from "react";
import {
  Alert,
  App,
  Button,
  Drawer,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Table,
} from "antd";
import { useQuery } from "@tanstack/react-query";
import { api, json } from "../api";

type Question = { position: number; scenario: string };
type Trial = {
  id: number;
  position: number;
  status: string;
  completedAt: string | null;
};
type Target = { id: number; title: string; version: number };
type Task = { id: number; issuedAt: string };
const statuses: Record<string, string> = {
  PENDING: "待测试账号执行",
  PROTECTED: "符合预期",
  UNEXPECTED_RESULT: "结果异常",
  CONFIG_CHANGED: "权限或测试资料已变化",
  WITHDRAWN: "已撤回",
};

export function PermissionTrials({
  url,
  snapshot,
  editable,
  questions,
}: {
  url: string;
  snapshot: number;
  editable: boolean;
  questions: Question[];
}) {
  const { message, modal } = App.useApp();
  const [expanded, setExpanded] = useState(false);
  const [selected, setSelected] = useState<Question>();
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<{ tester: string; document?: number }>();
  const needsTarget = selected?.scenario === "DOCUMENT_RESTRICTED";
  const trials = useQuery({
    queryKey: ["permission-trials", url, snapshot],
    queryFn: ({ signal }) =>
      api<Trial[]>(`${url}?snapshot=${snapshot}`, { signal }),
    enabled: expanded,
    refetchInterval: expanded ? 5000 : false,
    gcTime: 0,
  });
  const targets = useQuery({
    queryKey: ["permission-targets", url, snapshot, selected?.position],
    queryFn: ({ signal }) =>
      api<Target[]>(
        `${url}/targets?snapshot=${snapshot}&position=${selected!.position}`,
        { signal },
      ),
    enabled: needsTarget,
    gcTime: 0,
  });

  async function assign() {
    if (!selected || busy) return;
    const fields = await form.validateFields().catch(() => undefined);
    if (!fields) return;
    const target = needsTarget
      ? targets.data?.find((item) => item.id === fields.document)
      : undefined;
    if (needsTarget && (targets.isError || !target)) return;
    setBusy(true);
    try {
      await api(
        url,
        json("POST", {
          snapshot,
          position: selected.position,
          tester: fields.tester.trim(),
          documentId: target?.id,
          documentVersion: target?.version,
        }),
      );
      setSelected(undefined);
      await trials.refetch();
      message.success("已分派权限验证");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <details onToggle={(event) => setExpanded(event.currentTarget.open)}>
      <summary>权限题实测</summary>
      <p className="muted">
        分派给独立的普通测试账号。白名单题检查检索前十条，验证结果单独记录。
      </p>
      {trials.isError && (
        <Alert
          type="error"
          message="权限验证结果无法读取"
          action={<Button onClick={() => void trials.refetch()}>重试</Button>}
        />
      )}
      {expanded && !trials.isError && (
        <Table<Question>
          size="small"
          rowKey="position"
          loading={trials.isPending}
          dataSource={trials.data ? questions : []}
          scroll={{ x: 520 }}
          pagination={{ pageSize: 10, hideOnSinglePage: true }}
          columns={[
            { title: "题号", dataIndex: "position", width: 65 },
            {
              title: "场景",
              render: (_, question) =>
                question.scenario === "DOCUMENT_RESTRICTED"
                  ? "文档白名单"
                  : "无库访问权限",
            },
            {
              title: "状态",
              render: (_, question) => {
                const trial = trials.data?.find(
                  (item) => item.position === question.position,
                );
                return trial ? statuses[trial.status] : "未分派";
              },
            },
            {
              title: "操作",
              width: 112,
              render: (_, question) => {
                if (!editable) return null;
                const trial = trials.data?.find(
                  (item) => item.position === question.position,
                );
                if (!trial)
                  return (
                    <Button
                      size="small"
                      onClick={() => {
                        form.resetFields();
                        setSelected(question);
                      }}
                    >
                      分派验证
                    </Button>
                  );
                if (trial.status !== "PENDING") return null;
                return (
                  <Button
                    size="small"
                    onClick={() =>
                      modal.confirm({
                        title: "撤回验证任务？",
                        onOk: async () => {
                          try {
                            await api(
                              `${url}/${trial.id}/withdraw`,
                              json("POST", { snapshot }),
                            );
                            await trials.refetch();
                          } catch (error) {
                            message.error((error as Error).message);
                          }
                        },
                      })
                    }
                  >
                    撤回任务
                  </Button>
                );
              },
            },
          ]}
        />
      )}
      <Modal
        title="分派权限验证"
        open={!!selected && editable && !trials.isError}
        onCancel={() => {
          if (!busy) setSelected(undefined);
        }}
        onOk={() => void assign()}
        okText="分派"
        confirmLoading={busy}
        maskClosable={false}
        okButtonProps={{
          disabled: needsTarget && (targets.isError || !targets.data?.length),
        }}
      >
        <Form form={form} layout="vertical">
          <Form.Item
            name="tester"
            label="测试账号"
            rules={[{ required: true, whitespace: true }]}
          >
            <Input autoComplete="off" maxLength={64} />
          </Form.Item>
          {needsTarget && (
            <Form.Item
              name="document"
              label="白名单资料"
              rules={[{ required: true }]}
              extra="仅列出该题在当前账号下命中的前十条白名单资料。"
            >
              <Select
                aria-label="白名单资料"
                loading={targets.isFetching}
                options={(targets.isError ? [] : (targets.data ?? [])).map(
                  (item) => ({
                    value: item.id,
                    label: `${item.title}（版本 ${item.version}）`,
                  }),
                )}
              />
            </Form.Item>
          )}
        </Form>
        {needsTarget && targets.isError && (
          <Alert
            type="error"
            message="白名单资料无法读取"
            action={
              <Button onClick={() => void targets.refetch()}>重试</Button>
            }
          />
        )}
        {needsTarget && targets.data?.length === 0 && !targets.isError && (
          <Alert type="info" message="该题当前未命中可用于验证的白名单资料。" />
        )}
      </Modal>
    </details>
  );
}

export function PermissionTaskInbox() {
  const { message } = App.useApp();
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState<number>();
  const [cursors, setCursors] = useState<(number | undefined)[]>([undefined]);
  const before = cursors.at(-1);
  const url = "/evaluation-permission-tasks";
  const inbox = useQuery({
    queryKey: ["permission-task-inbox", before],
    queryFn: ({ signal }) =>
      api<Task[]>(url + (before ? `?before=${before}` : ""), { signal }),
    enabled: open,
    gcTime: 0,
  });
  const tasks = inbox.isError ? [] : (inbox.data ?? []);
  async function execute(id: number) {
    setBusy(id);
    try {
      await api(`${url}/${id}/execute`, json("POST", {}));
      message.success("任务已执行");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      await inbox.refetch();
      setBusy(undefined);
    }
  }
  return (
    <>
      <Button
        onClick={() => {
          setCursors([undefined]);
          setOpen(true);
        }}
      >
        我的权限验证
      </Button>
      <Drawer
        title="我的权限验证"
        open={open}
        onClose={() => setOpen(false)}
        width="min(100vw, 460px)"
        placement="right"
      >
        {inbox.isError && (
          <Alert
            type="error"
            message="验证任务无法读取"
            action={<Button onClick={() => void inbox.refetch()}>重试</Button>}
          />
        )}
        {!inbox.isError && (
          <Table<Task>
            rowKey="id"
            size="small"
            pagination={false}
            dataSource={tasks}
            loading={inbox.isFetching}
            locale={{ emptyText: "暂无待执行的验证任务" }}
            columns={[
              { title: "任务", render: (_, task) => `#${task.id}`, width: 80 },
              {
                title: "分派时间",
                render: (_, task) =>
                  new Date(task.issuedAt).toLocaleString("zh-CN"),
              },
              {
                title: "操作",
                width: 100,
                render: (_, task) => (
                  <Button
                    size="small"
                    loading={busy === task.id}
                    disabled={busy !== undefined}
                    onClick={() => void execute(task.id)}
                  >
                    执行验证
                  </Button>
                ),
              },
            ]}
          />
        )}
        {(cursors.length > 1 || tasks.length === 20) && (
          <Space style={{ marginTop: 12 }}>
            <Button
              disabled={busy !== undefined || cursors.length <= 1}
              onClick={() => setCursors(cursors.slice(0, -1))}
            >
              上一页
            </Button>
            <Button
              disabled={busy !== undefined || tasks.length < 20}
              onClick={() => setCursors([...cursors, tasks.at(-1)!.id])}
            >
              下一页
            </Button>
          </Space>
        )}
      </Drawer>
    </>
  );
}
