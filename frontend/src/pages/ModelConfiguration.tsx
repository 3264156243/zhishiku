import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Input,
  InputNumber,
  List,
  Select,
  Space,
  Spin,
  Tag,
} from "antd";
import { api, json } from "../api";
import EmbeddingIndex from '../components/EmbeddingIndex';
import ManagedAnswerProvider from "../components/ManagedAnswerProvider";
import "./ModelConfiguration.css";

type Parameters = {
  topK: number;
  searchMode: string;
  temperature: number;
  contextBudget: number;
};
type Configuration = {
  version: number;
  parameters: Parameters;
  changeNote: string;
  publishedRevision: number | null;
};
type Revision = {
  revision: number;
  parameters: Parameters;
  changeNote: string;
  engineId: string;
  indexProfile: string;
  publishedBy: string;
  publishedAt: string;
};
type History = { items: Revision[]; nextBefore: number | null };
type Capabilities = {
  engineId: string;
  indexProfile: string;
  reranking: boolean;
  vectorIndex: boolean;
  contextUnit: string;
};
const base = "/admin/model-configuration";

export default function ModelConfiguration({
  onDirtyChange,
}: {
  onDirtyChange: (value: boolean) => void;
}) {
  const { modal, message } = App.useApp();
  const cache = useQueryClient();
  const [draft, setDraft] = useState<Configuration>();
  const [busy, setBusy] = useState(false);
  const [composing, setComposing] = useState(false);
  const [providerDirty, setProviderDirty] = useState(false);
  const [before, setBefore] = useState<number>();
  const current = useQuery({
    queryKey: ["model-configuration"],
    queryFn: ({ signal }) => api<Configuration>(base, { signal }),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const capabilities = useQuery({
    queryKey: ["model-capabilities"],
    queryFn: ({ signal }) =>
      api<Capabilities>(base + "/capabilities", { signal }),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const history = useQuery({
    queryKey: ["model-configuration-history", before],
    queryFn: ({ signal }) =>
      api<History>(
        `${base}/revisions?size=10${before ? `&before=${before}` : ""}`,
        { signal },
      ),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const dirty =
    !!draft &&
    (!current.data ||
      JSON.stringify(draft.parameters) !==
        JSON.stringify(current.data.parameters) ||
      draft.changeNote !== current.data.changeNote);
  useEffect(() => {
    onDirtyChange(dirty || providerDirty);
    return () => onDirtyChange(false);
  }, [dirty, providerDirty, onDirtyChange]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (dirty || providerDirty || busy) event.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [dirty, providerDirty, busy]);

  async function action(work: () => Promise<Configuration>, success: string) {
    setBusy(true);
    try {
      const value = await work();
      cache.setQueryData(["model-configuration"], value);
      setDraft(undefined);
      setBefore(undefined);
      await cache.invalidateQueries({
        queryKey: ["model-configuration-history"],
      });
      message.success(success);
    } catch (error) {
      message.error((error as Error).message);
      await current.refetch();
    } finally {
      setBusy(false);
    }
  }
  if (current.isError || capabilities.isError)
    return (
      <Alert
        type="error"
        showIcon
        message="检索配置读取失败，旧内容已隐藏"
        action={
          <Button
            onClick={() => {
              void current.refetch();
              void capabilities.refetch();
            }}
          >
            重试检索配置
          </Button>
        }
      />
    );
  if (!current.data || !capabilities.data)
    return <Spin aria-label="正在读取检索配置" />;
  const value = draft ?? current.data;
  const conflict = !!draft && draft.version !== current.data.version;
  const p = value.parameters;
  function edit(parameters: Partial<Parameters>) {
    setDraft({ ...value, parameters: { ...p, ...parameters } });
  }
  function confirm(
    title: string,
    label: string,
    work: () => Promise<Configuration>,
    success: string,
  ) {
    modal.confirm({
      title,
      content: "后续问答将使用所选完整配置，已有轮次保留原配置记录。",
      okText: label,
      okButtonProps: { "aria-label": label },
      cancelText: "取消",
      onOk: () => action(work, success),
    });
  }
  return (
    <div className="model-configuration-page">
      <Alert
        type="info"
        showIcon
        message="配置用于知识问答"
        description="检索条数、检索方式、上下文预算和温度在发布后应用于后续问答。"
      />
      <p className="model-configuration-capabilities">
        索引 {capabilities.data.indexProfile} · 默认使用关键词检索
      </p>
      <div style={{ marginBottom: 12 }}>
        <Space wrap>
          <ManagedAnswerProvider onDirtyChange={setProviderDirty} />
          <EmbeddingIndex />
        </Space>
      </div>
      <div className="model-configuration-layout">
        <section className="model-configuration-form" aria-label="检索配置草稿">
          <header>
            <h2>检索与模型参数</h2>
            <Space wrap>
              <Tag>
                {current.data.publishedRevision
                  ? `全员配置 V${current.data.publishedRevision}`
                  : "使用内置配置"}
              </Tag>
              <span>草稿版本 {current.data.version}</span>
            </Space>
          </header>
          {conflict && (
            <Alert
              type="warning"
              showIcon
              message="配置已被其他窗口修改，当前草稿已保留"
            />
          )}
          <label htmlFor="model-top-k">最多检索资料数 TopK</label>
          <InputNumber
            id="model-top-k"
            aria-label="最多检索资料数"
            min={1}
            max={50}
            precision={0}
            value={p.topK}
            disabled={busy}
            onChange={(next) => {
              if (next !== null) edit({ topK: next });
            }}
          />
          <p>范围为1至50。检索结果继续按当前用户权限和资料有效期筛选。</p>
          <label htmlFor="model-search-mode">检索方式</label>
          <Select
            id="model-search-mode"
            aria-label="检索方式"
            value={p.searchMode}
            disabled={busy}
            options={[
              { value: "fulltext", label: "全文关键词" },
              { value: "exact", label: "连续文字匹配" },
            ]}
            onChange={(searchMode) => edit({ searchMode })}
          />
          <label htmlFor="model-context-budget">摘录上下文预算</label>
          <InputNumber
            id="model-context-budget"
            aria-label="摘录上下文预算"
            min={2048}
            max={64000}
            precision={0}
            value={p.contextBudget}
            disabled={busy}
            onChange={(next) => {
              if (next !== null) edit({ contextBudget: next });
            }}
          />
          <p>
            前问和完整摘录共同使用此字符预算，范围2048至64000。前问最多保留6轮、占预算四分之一且最多2048字符；超出时省略整轮。摘录超限时减少数量，单条超限会提示调整预算。
          </p>
          <label htmlFor="model-temperature">生成温度</label>
          <InputNumber
            id="model-temperature"
            aria-label="生成温度"
            min={0}
            max={2}
            step={0.1}
            precision={2}
            value={p.temperature}
            disabled={busy}
            onChange={(next) => {
              if (next !== null) edit({ temperature: next });
            }}
          />
          <p>范围 0 至 2，最多两位小数。</p>
          <label htmlFor="model-change-note">配置版本说明</label>
          <Input.TextArea
            id="model-change-note"
            aria-label="配置版本说明"
            value={value.changeNote}
            maxLength={500}
            disabled={busy}
            autoSize={{ minRows: 2, maxRows: 5 }}
            onCompositionStart={() => setComposing(true)}
            onCompositionEnd={() => setComposing(false)}
            onChange={(event) =>
              setDraft({ ...value, changeNote: event.target.value })
            }
          />
          <Space wrap>
            <Button
              type="primary"
              aria-label="保存检索配置草稿"
              loading={busy}
              disabled={!dirty || conflict || composing}
              onClick={() =>
                void action(
                  () =>
                    api(
                      base,
                      json("PUT", {
                        version: value.version,
                        parameters: p,
                        changeNote: value.changeNote,
                      }),
                    ),
                  "配置草稿已保存",
                )
              }
            >
              保存草稿
            </Button>
            <Button
              aria-label="全员发布检索配置"
              disabled={busy || dirty || conflict || composing}
              onClick={() =>
                confirm(
                  "将当前配置发布给全员？",
                  "确认全员发布配置",
                  () =>
                    api(
                      base + "/publish",
                      json("POST", { version: current.data!.version }),
                    ),
                  "检索配置已发布",
                )
              }
            >
              全员发布
            </Button>
            {draft && (
              <Button
                disabled={busy}
                onClick={() =>
                  modal.confirm({
                    title: "加载服务器配置并放弃未保存修改？",
                    okText: "确认加载配置",
                    okButtonProps: { "aria-label": "确认加载配置" },
                    cancelText: "继续编辑",
                    onOk: () => setDraft(undefined),
                  })
                }
              >
                加载服务器配置
              </Button>
            )}
          </Space>
          <p>
            索引切分长度由部署配置维护，可在向量索引面板查看当前策略。按库在线发布切分配置、向量模型与重排配置后续开放。更换嵌入模型或维度需要先准备兼容索引。
          </p>
        </section>
        <section
          className="model-configuration-history"
          aria-label="检索配置历史"
        >
          <h2>已发布配置</h2>
          {history.isError ? (
            <Alert
              type="error"
              message="配置历史读取失败，旧记录已隐藏"
              action={
                <Button onClick={() => void history.refetch()}>
                  重试配置历史
                </Button>
              }
            />
          ) : (
            <List
              loading={history.isPending}
              dataSource={history.data?.items ?? []}
              locale={{ emptyText: "尚未发布配置" }}
              renderItem={(item) => (
                <List.Item>
                  <div className="model-configuration-version">
                    <strong>
                      V{item.revision}{" "}
                      {item.revision === current.data!.publishedRevision && (
                        <Tag>全员启用</Tag>
                      )}
                    </strong>
                    <p>
                      最多{item.parameters.topK}份 ·{" "}
                      {item.parameters.searchMode === "fulltext"
                        ? "全文关键词"
                        : "连续文字匹配"}{" "}
                      · 预算{item.parameters.contextBudget}字符 · 温度
                      {item.parameters.temperature}
                    </p>
                    <p>{item.changeNote || "未填写版本说明"}</p>
                    <span>
                      {item.publishedBy} ·{" "}
                      {new Date(item.publishedAt).toLocaleString("zh-CN")}
                    </span>
                    <Button
                      aria-label={`启用检索配置V${item.revision}`}
                      disabled={
                        busy ||
                        dirty ||
                        conflict ||
                        composing ||
                        item.revision === current.data!.publishedRevision
                      }
                      onClick={() =>
                        confirm(
                          `将V${item.revision}启用为全员配置？`,
                          "确认启用检索配置",
                          () =>
                            api(
                              base + "/activate",
                              json("POST", {
                                version: current.data!.version,
                                revision: item.revision,
                              }),
                            ),
                          "已启用所选完整配置",
                        )
                      }
                    >
                      启用此版本
                    </Button>
                  </div>
                </List.Item>
              )}
            />
          )}
          <Space wrap>
            <Button
              disabled={before === undefined}
              onClick={() => setBefore(undefined)}
            >
              最新配置
            </Button>
            <Button
              disabled={!history.data?.nextBefore || history.isError}
              onClick={() => setBefore(history.data!.nextBefore!)}
            >
              更多配置
            </Button>
          </Space>
        </section>
      </div>
    </div>
  );
}
