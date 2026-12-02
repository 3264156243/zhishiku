import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Checkbox,
  Pagination,
  Segmented,
  Space,
  Spin,
  Tag,
} from "antd";
import type { DiffResult } from "../revisionDiff";

export interface RevisionPreview {
  number: number;
  filename: string;
  content: string;
  state: string;
}
const stateLabels: Record<string, string> = {
  DRAFT: "修订草稿",
  PENDING: "待审核",
  PUBLISHED: "已发布",
  CANCELLED: "已撤销",
};
const rowLabels = { added: "新增", removed: "删除", unchanged: "保留" };

export default function RevisionComparison({
  versions,
}: {
  versions: RevisionPreview[];
}) {
  const [mode, setMode] = useState("逐行差异");
  const [reversed, setReversed] = useState(false);
  const [onlyChanges, setOnlyChanges] = useState(true);
  const [page, setPage] = useState(1);
  const [computed, setComputed] = useState<{
    pair: string;
    result: DiffResult;
  }>();
  const before = versions[reversed ? 1 : 0];
  const after = versions[reversed ? 0 : 1];
  const pair = `${before.number}-${after.number}`;
  useEffect(() => {
    if (mode !== "逐行差异") return;
    setPage(1);
    if (before.content.length + after.content.length > 2_000_000) {
      setComputed({
        pair,
        result: {
          status: "limited",
          reason: "正文较长，请使用全文对照或下载原件核对。",
        },
      });
      return;
    }
    let worker: Worker;
    try {
      worker = new Worker(
        new URL("../workers/revisionDiff.worker.ts", import.meta.url),
        { type: "module" },
      );
    } catch {
      setComputed({
        pair,
        result: {
          status: "limited",
          reason: "差异计算暂不可用，请切换全文对照。",
        },
      });
      return;
    }
    const timeout = window.setTimeout(() => {
      worker.terminate();
      setComputed({
        pair,
        result: { status: "limited", reason: "差异计算超时，请切换全文对照。" },
      });
    }, 3000);
    worker.onmessage = (event: MessageEvent<DiffResult>) => {
      window.clearTimeout(timeout);
      setComputed({ pair, result: event.data });
      worker.terminate();
    };
    worker.onerror = (event) => {
      event.preventDefault();
      window.clearTimeout(timeout);
      setComputed({
        pair,
        result: {
          status: "limited",
          reason: "差异计算暂不可用，请切换全文对照。",
        },
      });
      worker.terminate();
    };
    worker.postMessage({ before: before.content, after: after.content });
    return () => {
      window.clearTimeout(timeout);
      worker.terminate();
    };
  }, [before.content, after.content, mode, pair]);
  const result = computed?.pair === pair ? computed.result : undefined;
  const rows =
    result?.status === "ready"
      ? result.rows.filter((row) => !onlyChanges || row.kind !== "unchanged")
      : [];
  const pageSize = 100;
  return (
    <>
      <Space wrap className="revision-diff-controls">
        <Segmented
          aria-label="版本对照方式"
          options={["逐行差异", "全文对照"]}
          value={mode}
          onChange={setMode}
        />
        <Button
          onClick={() => {
            setReversed(!reversed);
            setComputed(undefined);
          }}
        >
          交换方向
        </Button>
        <span>
          V{before.number} → V{after.number}
        </span>
      </Space>
      <div className="revision-comparison revision-diff-headings">
        {[before, after].map((item) => (
          <section key={item.number}>
            <h3>
              V{item.number} · {item.filename}
            </h3>
            <Tag>{stateLabels[item.state] ?? item.state}</Tag>
          </section>
        ))}
      </div>
      {mode === "全文对照" ? (
        <div className="revision-comparison">
          {[before, after].map((item) => (
            <section key={item.number} aria-label={`V${item.number}全文`}>
              <article className="document-content">{item.content}</article>
            </section>
          ))}
        </div>
      ) : !result ? (
        <Spin tip="正在计算版本差异">
          <div className="revision-diff-loading" />
        </Spin>
      ) : result.status === "limited" ? (
        <Alert
          type="info"
          showIcon
          message={result.reason}
          action={<Button onClick={() => setMode("全文对照")}>全文对照</Button>}
        />
      ) : (
        <>
          <Space wrap className="revision-diff-controls">
            <span aria-live="polite">
              新增 {result.added} 行 · 删除 {result.removed} 行
            </span>
            <Checkbox
              checked={onlyChanges}
              onChange={(event) => {
                setOnlyChanges(event.target.checked);
                setPage(1);
              }}
            >
              只看变化
            </Checkbox>
          </Space>
          {result.added === 0 && result.removed === 0 && (
            <Alert type="success" showIcon message="两个版本的正文一致" />
          )}
          {rows.length > 0 && (
            <table className="revision-diff-table" aria-label="逐行差异">
              <colgroup>
                <col className="diff-number-column" />
                <col className="diff-number-column" />
                <col className="diff-kind-column" />
                <col />
              </colgroup>
              <thead>
                <tr>
                  <th scope="col">旧行号</th>
                  <th scope="col">新行号</th>
                  <th scope="col">变化</th>
                  <th scope="col">内容</th>
                </tr>
              </thead>
              <tbody>
                {rows
                  .slice((page - 1) * pageSize, page * pageSize)
                  .map((row, index) => (
                    <tr key={`${page}-${index}`} className={`diff-${row.kind}`}>
                      <td>{row.oldLine ?? ""}</td>
                      <td>{row.newLine ?? ""}</td>
                      <td>{rowLabels[row.kind]}</td>
                      <td>
                        <span className="revision-diff-text">
                          {row.text || "\u00a0"}
                        </span>
                        {row.kind !== "unchanged" && row.ending !== "LF" && (
                          <span className="diff-line-ending">
                            {row.ending === "NONE"
                              ? "末尾无换行"
                              : "Windows换行"}
                          </span>
                        )}
                      </td>
                    </tr>
                  ))}
              </tbody>
            </table>
          )}
          {rows.length > pageSize && (
            <Pagination
              className="revision-diff-pagination"
              current={page}
              pageSize={pageSize}
              total={rows.length}
              onChange={setPage}
              showSizeChanger={false}
              simple
            />
          )}
        </>
      )}
    </>
  );
}
