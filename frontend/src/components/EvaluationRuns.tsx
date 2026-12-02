import { useEffect, useRef, useState } from "react";
import { Alert, App, Button, Select, Space, Table, Tag } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json } from "../api";
import { PermissionTrials } from "./EvaluationPermission";
import EvaluationAnswers from "./EvaluationAnswers";

type Run = { id: number; status: string; createdAt: string };
type Page = { items: Run[]; nextBefore: number | null };
type Step = { status: string; remaining: number; nextPosition: number | null };
type Row = {
  position: number;
  outcome: string;
  engine: string | null;
  hits: { documentId: number; version: number }[];
  targetCount: number | null;
  matchCount: number | null;
  durationMs: number | null;
};
type Report = {
  run: Run;
  total: number;
  completed: number;
  scored: number;
  recallAt10: number | null;
  zeroHitNoAnswer: number;
  noAnswerSearched: number;
  permissionPending: number;
  timedOut: number;
  unavailable: number;
  nextPosition: number | null;
  rows: Row[];
};

const states: Record<string, string> = {
  RUNNING: "可继续",
  COMPLETE: "已完成",
  CANCELLED: "已结束",
};
const outcomes: Record<string, string> = {
  SEARCHED: "已检索",
  PERMISSION_PENDING: "待权限验证",
  TIMEOUT: "检索超时",
  EVIDENCE_UNAVAILABLE: "标准证据不可用",
  CURRENTLY_HIDDEN: "当前权限或资料版本已变化",
};

export default function EvaluationRuns({
  url,
  snapshot,
  editable,
  questions,
  onDirtyChange,
}: {
  url: string;
  snapshot: number;
  editable: boolean;
  questions: { position: number; scenario: string }[];
  onDirtyChange: (dirty: boolean) => void;
}) {
  const { message, modal } = App.useApp();
  const cache = useQueryClient();
  const [runId, setRunId] = useState<number>();
  const [cursors, setCursors] = useState<(number | undefined)[]>([undefined]);
  const [busy, setBusy] = useState(false);
  const [running, setRunning] = useState(false);
  const [progress, setProgress] = useState<number>();
  const requestId = useRef<string>(undefined);
  const worker = useRef<{ controller: AbortController; pause: boolean }>(
    undefined,
  );
  useEffect(() => () => worker.current?.controller.abort(), []);

  const before = cursors.at(-1);
  const key = ["evaluation-runs", url, snapshot];
  const list = useQuery({
    queryKey: [...key, "list", before],
    queryFn: ({ signal }) =>
      api<Page>(
        `${url}?snapshot=${snapshot}${before ? `&before=${before}` : ""}`,
        {
          signal,
        },
      ),
    gcTime: 0,
  });
  const page = list.isError ? undefined : list.data;
  const selected =
    page?.items.find((item) => item.id === runId) ?? page?.items[0];
  const report = useQuery({
    queryKey: [...key, "report", selected?.id],
    queryFn: ({ signal }) =>
      api<Report>(`${url}/${selected!.id}?snapshot=${snapshot}`, { signal }),
    enabled: !!selected,
    gcTime: 0,
    refetchInterval: running ? false : 10000,
  });
  const result =
    list.isError || report.isError || running ? undefined : report.data;
  const active =
    cursors.length === 1 &&
    page?.items.some((item) => item.status === "RUNNING");
  const refresh = () => cache.invalidateQueries({ queryKey: key });

  async function change(action: () => Promise<void>) {
    setBusy(true);
    try {
      await action();
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      await refresh();
      setBusy(false);
    }
  }

  async function execute(current: Report) {
    if (worker.current || current.nextPosition === null) return;
    const task = { controller: new AbortController(), pause: false };
    worker.current = task;
    setProgress(current.completed);
    setRunning(true);
    try {
      let position: number | null = current.nextPosition;
      while (
        position !== null &&
        !task.pause &&
        !task.controller.signal.aborted
      ) {
        const step: Step = await api<Step>(`${url}/${current.run.id}/next`, {
          ...json("POST", { snapshot, position }),
          signal: task.controller.signal,
        });
        setProgress(current.total - step.remaining);
        position = step.nextPosition;
      }
    } catch (error) {
      if (!task.controller.signal.aborted)
        message.error((error as Error).message);
    } finally {
      worker.current = undefined;
      if (!task.controller.signal.aborted) {
        await refresh();
        setRunning(false);
        setProgress(undefined);
      }
    }
  }

  return (
    <Space direction="vertical" size="middle" style={{ width: "100%" }}>
      <Space wrap>
        {!!page?.items.length && (
          <Select
            aria-label="选择评测运行"
            value={selected?.id}
            disabled={busy || running}
            onChange={setRunId}
            style={{ width: "min(100%, 270px)" }}
            options={page.items.map((item) => ({
              value: item.id,
              label: `#${item.id} · ${new Date(item.createdAt).toLocaleString(
                "zh-CN",
                {
                  dateStyle: "short",
                  timeStyle: "short",
                },
              )} · ${states[item.status]}`,
            }))}
          />
        )}
        {editable && page && (
          <Button
            type={page.items.length ? "default" : "primary"}
            disabled={busy || running || active}
            onClick={() =>
              void change(async () => {
                requestId.current ??= crypto.randomUUID();
                const item = await api<Run>(
                  url,
                  json("POST", { snapshot, requestId: requestId.current }),
                );
                requestId.current = undefined;
                setCursors([undefined]);
                setRunId(item.id);
              })
            }
          >
            新建检索运行
          </Button>
        )}
        {editable && result?.run.status === "RUNNING" && (
          <>
            <Button
              type="primary"
              disabled={busy}
              onClick={() => void execute(result)}
            >
              {result.completed ? "继续运行" : "开始运行"}
            </Button>
            <Button
              disabled={busy}
              onClick={() =>
                modal.confirm({
                  title: "结束本次运行？",
                  content:
                    "已完成的题目会保留。剩余题目可通过新建运行重新评测。",
                  onOk: () =>
                    change(async () => {
                      await api(
                        `${url}/${result.run.id}/cancel`,
                        json("POST", { snapshot }),
                      );
                    }),
                })
              }
            >
              结束本次运行
            </Button>
          </>
        )}
        {running && (
          <Button
            onClick={() => {
              if (worker.current) worker.current.pause = true;
            }}
          >
            本题完成后暂停
          </Button>
        )}
      </Space>
      {(list.isError || report.isError) && (
        <Alert
          type="error"
          message="评测记录无法读取"
          action={<Button onClick={() => void refresh()}>重试</Button>}
        />
      )}
      {list.isPending && <div role="status">正在读取检索运行</div>}
      {page?.items.length === 0 && (
        <div className="muted">暂无检索运行记录</div>
      )}
      {running && (
        <div role="status">
          正在运行，已处理 {progress} / {report.data?.total} 题
        </div>
      )}
      {result && (
        <>
          <Space wrap>
            <Tag>{states[result.run.status]}</Tag>
            <span>
              已处理 {result.completed} / {result.total} 题
            </span>
            <strong>
              证据召回率 @10{" "}
              {result.recallAt10 === null
                ? "—"
                : `${(result.recallAt10 * 100).toFixed(1)}%`}
            </strong>
          </Space>
          <Space wrap className="muted">
            <span>参与计分 {result.scored} 题</span>
            {result.noAnswerSearched > 0 && (
              <span>
                无答案题零命中 {result.zeroHitNoAnswer} /{" "}
                {result.noAnswerSearched}
              </span>
            )}
            {result.permissionPending > 0 && (
              <span>权限题 {result.permissionPending} 题</span>
            )}
            {result.timedOut > 0 && <span>超时 {result.timedOut} 题</span>}
            {result.unavailable > 0 && (
              <span>证据不可用 {result.unavailable} 题</span>
            )}
          </Space>
          <details>
            <summary>查看逐题结果</summary>
            <p className="muted">
              检索使用当前账号权限。每道可计分题计算前十条命中中的标准证据比例，再对这些题取平均。无答案题记录零命中情况。权限题可在下方分派给独立测试账号。
            </p>
            <Table<Row>
              size="small"
              rowKey="position"
              dataSource={result.rows}
              scroll={{ x: 550 }}
              locale={{ emptyText: "暂无已处理题目" }}
              columns={[
                { title: "题号", dataIndex: "position", width: 64 },
                {
                  title: "结果",
                  render: (_, row) =>
                    row.targetCount
                      ? `标准证据 ${row.matchCount}/${row.targetCount}`
                      : outcomes[row.outcome],
                  width: 180,
                },
                {
                  title: "命中资料与版本",
                  render: (_, row) =>
                    row.outcome === "SEARCHED" &&
                    (row.hits.length ? (
                      <details>
                        <summary>{row.hits.length} 份资料</summary>
                        <ol>
                          {row.hits.map((hit) => (
                            <li key={hit.documentId}>
                              资料 #{hit.documentId} · 版本 {hit.version}
                            </li>
                          ))}
                        </ol>
                      </details>
                    ) : (
                      "无命中"
                    )),
                },
                {
                  title: "耗时",
                  width: 88,
                  render: (_, row) =>
                    row.durationMs === null ? "—" : `${row.durationMs} ms`,
                },
              ]}
            />
          </details>
          {result.permissionPending > 0 && result.run.status === "COMPLETE" && (
            <PermissionTrials
              key={result.run.id}
              url={`${url}/${result.run.id}/permission-trials`}
              snapshot={snapshot}
              editable={editable}
              questions={questions.filter((question) =>
                result.rows.some(
                  (row) =>
                    row.position === question.position &&
                    row.outcome === "PERMISSION_PENDING",
                ),
              )}
            />
          )}
          {result.run.status === "COMPLETE" && (
            <EvaluationAnswers
              key={result.run.id}
              url={`${url}/${result.run.id}/answers`}
              snapshot={snapshot}
              editable={editable}
              onDirtyChange={onDirtyChange}
            />
          )}
        </>
      )}
      {(cursors.length > 1 || page?.nextBefore) && (
        <Space>
          <Button
            disabled={running || busy || cursors.length === 1}
            onClick={() => setCursors(cursors.slice(0, -1))}
          >
            上一页
          </Button>
          <Button
            disabled={running || busy || !page?.nextBefore}
            onClick={() => setCursors([...cursors, page!.nextBefore!])}
          >
            下一页
          </Button>
        </Space>
      )}
    </Space>
  );
}
