import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert, App, Button, Collapse, Drawer, Empty, Form, InputNumber, Progress, Space, Spin, Tag,
} from "antd";
import { SyncOutlined } from "@ant-design/icons";
import { api, isSessionChanged, json } from "../api";
import "./DirectorySync.css";

const endpoint = "/admin/directory-sync";
const batchStates = {
  STAGING: { label: "等待分页", color: "processing" },
  READY: { label: "待提交", color: "gold" },
  COMMITTED: { label: "已提交", color: "success" },
  INCOMPLETE: { label: "批次不完整", color: "default" },
};

interface Batch {
  id: string;
  state: keyof typeof batchStates;
  fromCursor: number;
  toCursor: number;
  expectedPeople: number;
  receivedPeople: number;
  nextPage: number;
  appliedPeople: number;
  skippedPeople: number;
}

interface Overview {
  cursor: number;
  recent: Batch[];
}

interface PageFile {
  number: number;
  last: boolean;
  changes: { revision: number }[];
}

function cursorLabel(cursor: number) {
  return Number.isSafeInteger(cursor) ? String(cursor) : "超出网页输入范围";
}

function StateTag({ batch }: { batch: Batch }) {
  const state = batchStates[batch.state];
  return <Tag color={state.color}>{state.label}</Tag>;
}

function StagePage({ batch, disabled, submit }: {
  batch: Batch;
  disabled: boolean;
  submit: (page: PageFile) => void;
}) {
  const [selected, setSelected] = useState<{ name: string; page: PageFile }>();
  const [reading, setReading] = useState(false);
  const [error, setError] = useState("");

  async function read(file: File) {
    setSelected(undefined);
    setError("");
    setReading(true);
    try {
      if (!file.size || file.size > 256 * 1024) throw new Error("请选择不超过 256 KiB 的非空 JSON 文件");
      let page: PageFile;
      try {
        page = JSON.parse(new TextDecoder("utf-8", { fatal: true }).decode(await file.arrayBuffer()));
      } catch {
        throw new Error("无法读取 JSON，请检查文件格式和 UTF-8 编码");
      }
      if (!page || page.number !== batch.nextPage)
        throw new Error(`请选择页码为 ${batch.nextPage} 的目录分页`);
      if (typeof page.last !== "boolean" || !Array.isArray(page.changes) || page.changes.length > 100)
        throw new Error("文件需包含末页标志和人员列表，每页最多 100 条");
      if (page.changes.some(record => !record || !Number.isSafeInteger(record.revision) || record.revision < 1))
        throw new Error("每条人员记录需包含网页可准确读取的正整数版本号");
      const received = batch.receivedPeople + page.changes.length;
      if ((!page.changes.length && batch.expectedPeople !== 0) ||
          received > batch.expectedPeople ||
          page.last !== (received === batch.expectedPeople) ||
          (!page.last && page.number === 19))
        throw new Error("本页人数、末页标志或页数与批次声明不一致");
      setSelected({ name: file.name, page });
    } catch (reason) {
      setError((reason as Error).message);
    } finally {
      setReading(false);
    }
  }

  return (
    <div className="directory-sync-stage">
      <label>
        <span>选择页码为 {batch.nextPage} 的 JSON 文件</span>
        <input type="file" accept=".json,application/json" disabled={disabled || reading} onChange={event => {
          const file = event.currentTarget.files?.[0];
          event.currentTarget.value = "";
          if (file) void read(file);
        }} />
      </label>
      {error && <Alert type="error" showIcon message={error} />}
      {selected && (
        <p className="muted directory-sync-file">
          {selected.name} · {selected.page.changes.length} 条记录{selected.page.last && " · 末页"}
        </p>
      )}
      <Button type="primary" disabled={!selected || disabled || reading} onClick={() => selected && submit(selected.page)}>
        暂存本页
      </Button>
    </div>
  );
}

function SyncPanel({ close }: { close: () => void }) {
  const { modal } = App.useApp();
  const cache = useQueryClient();
  const overview = useQuery({
    queryKey: ["directory-sync"],
    queryFn: ({ signal }) => api<Overview>(endpoint, { signal }),
    gcTime: 0,
    retry: false,
  });
  const inFlight = useRef(false);
  const panel = useRef<HTMLDivElement>(null);
  const [busy, setBusy] = useState(false);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState("");
  const [status, setStatus] = useState("");
  const data = overview.isError ? undefined : overview.data;
  const active = data?.recent.find(batch => batch.state === "STAGING" || batch.state === "READY");
  const history = data?.recent.filter(batch => batch !== active) ?? [];
  const disabled = busy || overview.isFetching;

  useEffect(() => {
    if (!disabled && document.activeElement === document.body) panel.current?.focus();
  }, [disabled]);

  async function change(path: string, input: RequestInit, success?: (batch: Batch) => void) {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true);
    setError("");
    setStatus("");
    try {
      const updated = await api<Batch>(endpoint + path, input);
      success?.(updated);
    } catch (reason) {
      if (isSessionChanged(reason)) return;
      setError((reason as Error).message);
    } finally {
      await overview.refetch();
      inFlight.current = false;
      setBusy(false);
    }
  }

  function finish(batch: Batch, action: "commit" | "incomplete") {
    const commit = action === "commit";
    modal.confirm({
      title: commit ? "提交目录同步批次？" : "标记批次不完整？",
      content: commit
        ? "提交后将更新人员归属，明确离职的账号将停用。请确认目录分页来自受信任的企业目录。"
        : "本批次已暂存的分页将清除。账号和已提交游标保留，可从该游标重新建立批次。",
      okText: commit ? "提交同步" : "清除暂存分页",
      okButtonProps: { danger: !commit },
      cancelText: "取消",
      onOk: () => change(`/${batch.id}/${action}`, { method: "POST" }, result => {
        if (commit) {
          void cache.invalidateQueries({ queryKey: ["users"] });
          void cache.invalidateQueries({ queryKey: ["departments"] });
          setStatus(`同步已提交，共生效 ${result.appliedPeople} 条，跳过 ${result.skippedPeople} 条`);
        } else {
          setStatus("已清除暂存分页，可从当前游标重新开始");
        }
      }),
    });
  }

  return (
    <Drawer
      title="目录同步"
      width="min(660px, 100vw)"
      open
      onClose={close}
      maskClosable={false}
      keyboard={!busy}
      closable={!busy}
      extra={<Button loading={overview.isFetching && !busy} disabled={busy} onClick={() => void overview.refetch()}>刷新</Button>}
    >
      <div className="directory-sync-panel" ref={panel} tabIndex={-1}>
        {overview.isLoading && <Spin aria-label="正在获取同步批次" />}
        {overview.isError && <Alert type="error" showIcon message="无法读取目录同步状态" description={overview.error.message} />}
        {error && <Alert type="error" showIcon message="同步操作未完成" description={error} />}
        {status && <Alert type="success" role="status" showIcon message={status} />}
        {data && (
          <>
            <div className="directory-sync-toolbar">
              <div>
                <div className="muted">已提交游标</div>
                <strong>{cursorLabel(data.cursor)}</strong>
              </div>
              {!active && !creating && (
                <Button type="primary" disabled={disabled || !Number.isSafeInteger(data.cursor) || data.cursor >= Number.MAX_SAFE_INTEGER} onClick={() => setCreating(true)}>
                  新建同步批次
                </Button>
              )}
            </div>
            {creating && !active && data.cursor < Number.MAX_SAFE_INTEGER && Number.isSafeInteger(data.cursor) && (
              <section className="directory-sync-section" aria-label="新建同步批次">
                <p className="muted">从当前游标开始。请按目录导出填写终点游标和整批人数。</p>
                <Form<{ toCursor: number; expectedPeople: number }> key={data.cursor} layout="vertical" onFinish={values => {
                  if (!disabled) void change("", json("POST", { ...values, fromCursor: data.cursor }), () => {
                    setCreating(false);
                  });
                }}>
                  <div className="directory-sync-fields">
                    <Form.Item name="toCursor" label="终点游标" rules={[{ required: true, type: "integer", min: data.cursor + 1, max: Number.MAX_SAFE_INTEGER, message: "请输入大于当前游标的整数" }]}>
                      <InputNumber min={data.cursor + 1} max={Number.MAX_SAFE_INTEGER} precision={0} disabled={disabled} />
                    </Form.Item>
                    <Form.Item name="expectedPeople" label="整批人数" rules={[{ required: true, type: "integer", min: 0, max: 500, message: "请输入 0 至 500 之间的整数" }]}>
                      <InputNumber min={0} max={500} precision={0} disabled={disabled} />
                    </Form.Item>
                  </div>
                  <Space>
                    <Button type="primary" htmlType="submit" disabled={disabled}>创建批次</Button>
                    <Button disabled={busy} onClick={() => setCreating(false)}>取消</Button>
                  </Space>
                </Form>
              </section>
            )}
            {active && (
              <section className="directory-sync-section" aria-labelledby="directory-sync-active">
                <div className="directory-sync-toolbar">
                  <h2 id="directory-sync-active">当前批次</h2>
                  <StateTag batch={active} />
                </div>
                <p className="muted">游标 {cursorLabel(active.fromCursor)} 至 {cursorLabel(active.toCursor)} · 已暂存 {active.receivedPeople} / {active.expectedPeople} 条</p>
                <Progress percent={active.state === "READY" ? 100 : Math.round(active.receivedPeople * 100 / (active.expectedPeople || 1))} showInfo={false} />
                <p className="muted">{active.state === "STAGING" ? "从列出的页码继续暂存。所有分页到齐后才能提交。" : "分页已齐，提交后才会更新账号和部门。"}</p>
                {active.state === "STAGING" && (
                  <StagePage key={`${active.id}/${active.nextPage}`} batch={active} disabled={disabled} submit={page => {
                    void change(`/${active.id}/pages`, json("POST", page));
                  }} />
                )}
                <Space wrap className="directory-sync-actions">
                  {active.state === "READY" && <Button type="primary" disabled={disabled} onClick={() => finish(active, "commit")}>提交同步</Button>}
                  <Button disabled={disabled} onClick={() => finish(active, "incomplete")}>标记不完整</Button>
                </Space>
              </section>
            )}
            <section aria-labelledby="directory-sync-history">
              <h2 id="directory-sync-history">近期批次</h2>
              {history.length ? <Collapse size="small" items={history.map(batch => ({
                key: batch.id,
                label: <span>游标 {cursorLabel(batch.fromCursor)} 至 {cursorLabel(batch.toCursor)}</span>,
                extra: <StateTag batch={batch} />,
                children: <div className="directory-sync-detail">
                  <p>批次编号 {batch.id}</p>
                  <p>已暂存 {batch.receivedPeople} / {batch.expectedPeople} 条</p>
                  {batch.state === "COMMITTED" && <p>生效 {batch.appliedPeople} 条 · 跳过 {batch.skippedPeople} 条</p>}
                </div>,
              }))} /> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无已结束批次" />}
            </section>
          </>
        )}
      </div>
    </Drawer>
  );
}

export default function DirectorySync() {
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  return (
    <>
      <Button ref={trigger} icon={<SyncOutlined aria-hidden />} onClick={() => setOpen(true)}>目录同步</Button>
      {open && <SyncPanel close={() => {
        setOpen(false);
        requestAnimationFrame(() => trigger.current?.focus());
      }} />}
    </>
  );
}
