import { Alert, App, Button, Drawer, Empty, Input, Popconfirm, Select, Space, Table, Tag } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json } from "../api";
import { parseStates } from "../labels";
import { useState } from "react";
import "./Tasks.css";
import EmbeddingIndex from "../components/EmbeddingIndex";
import ParseTaskReport from "../components/ParseTaskReport";

interface Task {
  id: number;
  documentId: number;
  title: string;
  filename: string;
  state: string;
  attempts: number;
  maxAttempts: number;
  version: number;
  errorMessage?: string;
  updatedAt: string;
  libraryState: string;
  revisionNumber: number;
  canRetry: boolean;
  canCancel: boolean;
  hasReport: boolean;
}

interface Outcome { id: number; state: "SUCCEEDED" | "REJECTED" | "UNKNOWN" | "NOT_ATTEMPTED"; status: number; message: string }
const outcomeLabels = { SUCCEEDED: "已执行", REJECTED: "未执行", UNKNOWN: "待核实", NOT_ATTEMPTED: "未尝试" };

export default function Tasks({ read, admin = false }: { read: (id: number) => void; admin?: boolean }) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [busy, setBusy] = useState<number>();
  const [batchBusy, setBatchBusy] = useState(false);
  const [selection, setSelection] = useState<React.Key[]>([]);
  const [filter, setFilter] = useState("all");
  const [keyword, setKeyword] = useState("");
  const [outcomes, setOutcomes] = useState<Outcome[]>();
  const [outcomesOpen, setOutcomesOpen] = useState(false);
  const tasks = useQuery({
    queryKey: ["tasks"],
    queryFn: () => api<Task[]>("/tasks"),
    refetchInterval: 2000,
  });
  const capabilities = useQuery({
    queryKey: ["processing-capabilities"],
    queryFn: () =>
      api<{ connected: boolean; ocrAvailable: boolean }>(
        "/processing/capabilities",
      ),
    refetchInterval: 15000,
  });
  const visible = (tasks.isError ? [] : tasks.data ?? []).filter(task => {
    const matches = (task.title + " " + task.filename).toLowerCase().includes(keyword.trim().toLowerCase());
    const state = filter === "all" || (filter === "active" ? ["QUEUED", "RUNNING", "RETRY_WAIT"].includes(task.state)
      : filter === "failed" ? ["FAILED", "CANCELLED"].includes(task.state) : task.state === "SUCCEEDED");
    return matches && state;
  });
  const selected = visible.filter(task => selection.includes(task.id));
  const locked = batchBusy || busy !== undefined;
  function batch(action: "retry" | "cancel") {
    const eligible = selected.filter(task => action === "retry" ? task.canRetry : task.canCancel);
    if (!eligible.length || locked || tasks.isError) return;
    const label = action === "retry" ? "重新处理" : "取消处理";
    modal.confirm({
      title: `批量${label} ${eligible.length} 项任务？`,
      content: `本次选择 ${selected.length} 项，其中 ${eligible.length} 项符合操作条件。每项独立提交，并逐项返回结果。`,
      okText: `确认${label}`,
      cancelText: "返回任务",
      okButtonProps: { danger: action === "cancel" },
      onOk: async () => {
        setBatchBusy(true);
        try {
          const result = await api<Outcome[]>("/tasks/batch", json("POST", {
            action, items: eligible.map(task => ({ id: task.id, version: task.version })),
          }));
          if (result.some(item => item.status === 401)) {
            window.dispatchEvent(new Event("session-expired"));
            return;
          }
          setOutcomes(result);
          setOutcomesOpen(true);
          setSelection([]);
          await cache.invalidateQueries();
        } catch (error) {
          message.error((error as Error).message);
          await cache.invalidateQueries({ queryKey: ["tasks"] });
        } finally {
          setBatchBusy(false);
        }
      },
    });
  }
  async function act(task: Task, action: "retry" | "cancel") {
    setBusy(task.id);
    try {
      await api(
        `/tasks/${task.id}/${action}`,
        json("POST", { version: task.version }),
      );
      await cache.invalidateQueries();
      message.success(action === "retry" ? "已重新排队" : "已取消处理");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(undefined);
    }
  }
  return (
    <>
      {(capabilities.isError || (capabilities.isSuccess && !capabilities.data.connected)) && <Alert
        showIcon
        type="warning"
        message={
          capabilities.isError
            ? "暂时无法确认文档处理服务状态，请稍后重试"
            : "文档处理服务暂未连接，已导入资料将保留在队列中"
        }
        description="显示最近100项有权管理的任务。失败或取消后可重试，归档知识库中的任务会暂停。"
        className="content-alert"
      />}
      {admin && <div className="task-batch-toolbar"><span className="muted">解析任务在下方处理，向量索引任务可独立打开查看。</span><EmbeddingIndex label="索引任务" /></div>}
      <div className="task-toolbar">
        <Input aria-label="筛选当前任务" placeholder="在当前任务中查找资料" allowClear value={keyword}
          onChange={event => { setKeyword(event.target.value); setSelection([]); }} />
        <Select aria-label="任务状态筛选" value={filter}
          options={[{ value: "all", label: "全部状态" }, { value: "active", label: "待处理及处理中" },
            { value: "failed", label: "失败及已取消" }, { value: "completed", label: "已完成" }]}
          onChange={value => { setFilter(value); setSelection([]); }} />
        <Button loading={tasks.isFetching} disabled={locked} onClick={() => void tasks.refetch()}>刷新任务</Button>
      </div>
      <div className="task-batch-toolbar">
        <span className="muted">最近 100 项有权查看的任务，每批最多选择 20 项。已选 {selected.length} 项。</span>
        <Space wrap>
          <Button disabled={locked || !selected.some(task => task.canRetry)} onClick={() => batch("retry")}>批量重新处理</Button>
          <Button danger disabled={locked || !selected.some(task => task.canCancel)} onClick={() => batch("cancel")}>批量取消处理</Button>
        </Space>
      </div>
      {tasks.isError && (
        <Alert type="error" message={(tasks.error as Error).message} />
      )}
      <Table<Task>
        rowKey="id"
        loading={tasks.isLoading}
        dataSource={visible}
        rowSelection={{
          selectedRowKeys: selection,
          onChange: keys => {
            if (keys.length > 20) message.warning("每批最多选择20项任务");
            else setSelection(keys);
          },
          getCheckboxProps: task => ({ disabled: locked || (!task.canRetry && !task.canCancel), name: `选择任务：${task.title}` }),
        }}
        scroll={{ x: 840 }}
        locale={{
          emptyText: (
            <Empty description="还没有文档处理任务，导入PDF、Office文档或图片后可在此查看" />
          ),
        }}
        columns={[
          {
            title: "资料",
            dataIndex: "title",
            render: (title, task) => (
              <>
                <Button type="link" onClick={() => read(task.documentId)}>
                  {title}
                </Button>
                <div className="muted">{task.filename}</div>
                <Tag>
                  {task.revisionNumber
                    ? `内容修订 V${task.revisionNumber}`
                    : "初次导入"}
                </Tag>
                {!!task.revisionNumber && (
                  <div className="muted">打开资料后在“内容版本”中查看修订</div>
                )}
              </>
            ),
          },
          {
            title: "处理状态",
            dataIndex: "state",
            render: (state, task) => (
              <>
                <Tag
                  color={
                    state === "SUCCEEDED"
                      ? "green"
                      : state === "FAILED"
                        ? "red"
                        : "default"
                  }
                >
                  {parseStates[state] ?? state}
                </Tag>
                {task.libraryState === "ARCHIVED" &&
                  ["QUEUED", "RUNNING", "RETRY_WAIT"].includes(state) && (
                    <Tag color="gold">归档暂停</Tag>
                  )}
              </>
            ),
          },
          {
            title: "尝试次数",
            render: (_, task) => `${task.attempts} / ${task.maxAttempts}`,
          },
          {
            title: "处理说明",
            dataIndex: "errorMessage",
            render: (value) => value || "—",
          },
          {
            title: "更新时间",
            dataIndex: "updatedAt",
            render: (value) => new Date(value).toLocaleString("zh-CN"),
          },
          {
            title: "操作",
            render: (_, task) => (
              <Space>
                {task.hasReport && <ParseTaskReport taskId={task.id} />}
                {task.canRetry && (
                    <Button
                      loading={busy === task.id} disabled={locked}
                      onClick={() => void act(task, "retry")}
                    >
                      重新处理
                    </Button>
                  )}
                {task.canCancel && (
                  <Popconfirm
                    title="取消此资料的处理任务？"
                    onConfirm={() => act(task, "cancel")}
                  >
                    <Button loading={busy === task.id} disabled={locked}>取消</Button>
                  </Popconfirm>
                )}
              </Space>
            ),
          },
        ]}
      />
      <Drawer title="批处理结果" open={outcomesOpen} onClose={() => setOutcomesOpen(false)}
        width="min(650px, 100vw)" destroyOnHidden>
        <p>{outcomes?.filter(item => item.state === "SUCCEEDED").length ?? 0} 项已执行，共 {outcomes?.length ?? 0} 项。请以刷新后的任务状态为准。</p>
        <Table<Outcome> rowKey="id" dataSource={outcomes} size="small" pagination={false} columns={[
          { title: "任务", dataIndex: "id", render: id => `#${id}` },
          { title: "结果", dataIndex: "state", render: (state: Outcome["state"]) => <Tag color={state === "SUCCEEDED" ? "success" : "warning"}>{outcomeLabels[state]}</Tag> },
          { title: "说明", dataIndex: "message" },
        ]} />
      </Drawer>
    </>
  );
}
