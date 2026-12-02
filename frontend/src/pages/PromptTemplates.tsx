import { useCallback, useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Input,
  List,
  Popconfirm,
  Select,
  Space,
  Spin,
  Tag,
} from "antd";
import { api, json } from "../api";
import "./PromptTemplates.css";

type Template = {
  key: string;
  version: number;
  systemPrompt: string;
  businessPrompt: string;
  changeNote: string;
  publishedRevision: number | null;
  updatedAt: string;
};
type Revision = {
  revision: number;
  systemPrompt: string;
  businessPrompt: string;
  changeNote: string;
  fingerprint: string;
  publishedBy: string;
  publishedAt: string;
};
type History = {
  items: Pick<
    Revision,
    "revision" | "changeNote" | "publishedBy" | "publishedAt"
  >[];
  nextBefore: number | null;
};
type Draft = Pick<
  Template,
  "version" | "systemPrompt" | "businessPrompt" | "changeNote"
>;

function TemplateEditor({
  scope,
  onDirtyChange,
}: {
  scope: string;
  onDirtyChange: (value: boolean) => void;
}) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [draft, setDraft] = useState<Draft>();
  const [busy, setBusy] = useState(false);
  const [composing, setComposing] = useState(false);
  const [before, setBefore] = useState<number>();
  const [selectedRevision, setSelectedRevision] = useState<number>();
  const current = useQuery({
    queryKey: ["prompt-template", scope],
    queryFn: ({ signal }) =>
      api<Template>(`/admin/prompt-templates/${scope}`, { signal }),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const history = useQuery({
    queryKey: ["prompt-history", scope, before],
    queryFn: ({ signal }) =>
      api<History>(
        `/admin/prompt-templates/${scope}/revisions?size=10${before ? `&before=${before}` : ""}`,
        { signal },
      ),
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const revision = useQuery({
    queryKey: ["prompt-revision", scope, selectedRevision],
    queryFn: ({ signal }) =>
      api<Revision>(
        `/admin/prompt-templates/${scope}/revisions/${selectedRevision}`,
        { signal },
      ),
    enabled: selectedRevision !== undefined,
    refetchInterval: 5000,
    retry: false,
    gcTime: 0,
  });
  const dirty =
    !!draft &&
    (!current.data ||
      draft.systemPrompt !== current.data.systemPrompt ||
      draft.businessPrompt !== current.data.businessPrompt ||
      draft.changeNote !== current.data.changeNote);
  useEffect(() => {
    onDirtyChange(dirty);
    return () => onDirtyChange(false);
  }, [dirty, onDirtyChange]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (dirty || busy) event.preventDefault();
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [dirty, busy]);
  async function action(work: () => Promise<Template>, success: string) {
    setBusy(true);
    try {
      const result = await work();
      cache.setQueryData(["prompt-template", scope], result);
      setDraft(undefined);
      setBefore(undefined);
      await cache.invalidateQueries({ queryKey: ["prompt-history", scope] });
      message.success(success);
    } catch (error) {
      message.error((error as Error).message);
      await current.refetch();
    } finally {
      setBusy(false);
    }
  }
  if (current.isError)
    return (
      <Alert
        type="error"
        showIcon
        message="提示词读取失败，旧内容已隐藏"
        action={
          <Button onClick={() => void current.refetch()}>重试提示词</Button>
        }
      />
    );
  if (!current.data) return <Spin aria-label="正在读取提示词" />;
  const value = draft ?? current.data;
  const conflict = !!draft && draft.version !== current.data.version;
  const invalid = !value.systemPrompt.trim() || !value.businessPrompt.trim();
  function edit(patch: Partial<Draft>) {
    setDraft({ ...value, ...patch });
  }
  const composition = {
    onCompositionStart: () => setComposing(true),
    onCompositionEnd: () => setComposing(false),
  };
  return (
    <div className="prompt-template-layout">
      <section className="prompt-template-form" aria-label="提示词草稿">
        <header>
          <h2>{scope === "QA" ? "问答提示词" : "写作提示词"}</h2>
          <Space wrap>
            <Tag>
              {current.data.publishedRevision
                ? `已启用 V${current.data.publishedRevision}`
                : "尚未发布"}
            </Tag>
            <span>草稿版本 {current.data.version}</span>
          </Space>
        </header>
        {scope === "WRITING" && (
          <Alert
            type="info"
            message="写作场景已支持模板版本管理，生成流程将在模型联调阶段接入。"
          />
        )}
        {conflict && (
          <Alert
            type="warning"
            showIcon
            message="服务器已有新版本，当前草稿已保留"
            description="请核对最新内容后重新编辑。"
          />
        )}
        <label htmlFor="prompt-system">系统提示词</label>
        <Input.TextArea
          id="prompt-system"
          aria-label="系统提示词"
          value={value.systemPrompt}
          maxLength={4000}
          showCount
          autoSize={{ minRows: 4, maxRows: 12 }}
          disabled={busy}
          onChange={(event) => edit({ systemPrompt: event.target.value })}
          {...composition}
        />
        <label htmlFor="prompt-business">业务提示词</label>
        <Input.TextArea
          id="prompt-business"
          aria-label="业务提示词"
          value={value.businessPrompt}
          maxLength={8000}
          showCount
          autoSize={{ minRows: 6, maxRows: 16 }}
          disabled={busy}
          onChange={(event) => edit({ businessPrompt: event.target.value })}
          {...composition}
        />
        <p className="prompt-variable-help">
          {scope === "QA"
            ? "可使用 {{question}} 和 {{context}} 分别插入用户问题与当前授权摘录。"
            : "可使用 {{input}} 插入用户选定的写作输入。"}{" "}
          系统提示词填写固定指令。
        </p>
        <label htmlFor="prompt-change-note">版本说明</label>
        <Input.TextArea
          id="prompt-change-note"
          aria-label="版本说明"
          value={value.changeNote}
          maxLength={500}
          autoSize={{ minRows: 2, maxRows: 5 }}
          disabled={busy}
          onChange={(event) => edit({ changeNote: event.target.value })}
          {...composition}
        />
        <Space wrap>
          <Button
          aria-label="保存提示词草稿"
            type="primary"
            loading={busy}
            disabled={!dirty || invalid || conflict || composing}
            onClick={() =>
              void action(
                () =>
                  api(`/admin/prompt-templates/${scope}`, json("PUT", value)),
                "草稿已保存，发布后用于后续调用",
              )
            }
          >
            保存提示词草稿
          </Button>
          <Popconfirm
            title="发布当前已保存的系统与业务提示词？"
          okText="确认发布"
          okButtonProps={{ "aria-label": "确认发布提示词" }}
            description="发布后，后续调用将记录这个完整版本。"
            onConfirm={() =>
              action(
                () =>
                  api(
                    `/admin/prompt-templates/${scope}/publish`,
                    json("POST", { version: current.data!.version }),
                  ),
                "提示词已发布",
              )
            }
          >
            <Button disabled={dirty || busy || invalid || composing}>
              发布提示词
            </Button>
          </Popconfirm>
          {draft && (
            <Popconfirm
              title="放弃本机修改并加载服务器草稿？"
            okText="确认加载"
            okButtonProps={{ "aria-label": "确认加载服务器草稿" }}
              onConfirm={() => {
                setDraft(undefined);
                void current.refetch();
              }}
            >
              <Button disabled={busy || composing}>加载服务器草稿</Button>
            </Popconfirm>
          )}
        </Space>
      </section>
      <section
        className="prompt-template-history"
        aria-label="已发布提示词版本"
      >
        <h2>已发布版本</h2>
        {history.isError ? (
          <Alert
            type="error"
            message="版本历史读取失败，旧记录已隐藏"
            action={
              <Button onClick={() => void history.refetch()}>
                重试版本历史
              </Button>
            }
          />
        ) : (
          <>
            <List
              loading={history.isPending}
              dataSource={history.data?.items}
              locale={{ emptyText: "还没有发布记录" }}
              renderItem={(item) => (
                <List.Item>
                  <div className="prompt-version-row">
                    <div>
                      <strong>V{item.revision}</strong>
                      {item.revision === current.data!.publishedRevision && (
                        <Tag>当前启用</Tag>
                      )}
                      <p>{item.changeNote || "未填写版本说明"}</p>
                      <span>
                        {item.publishedBy} ·{" "}
                        {new Date(item.publishedAt).toLocaleString("zh-CN")}
                      </span>
                    </div>
                    <Space wrap>
                      <Button
                        aria-label={`查看提示词V${item.revision}`}
                        onClick={() => setSelectedRevision(item.revision)}
                      >
                        查看
                      </Button>
                      <Popconfirm
                        title={`启用已发布版本V${item.revision}？`}
                        okText="确认启用"
                        okButtonProps={{ "aria-label": "确认启用提示词" }}
                        description="后续调用将切换至该完整版本。"
                        onConfirm={() =>
                          action(
                            () =>
                              api(
                                `/admin/prompt-templates/${scope}/activate`,
                                json("POST", {
                                  version: current.data!.version,
                                  revision: item.revision,
                                }),
                              ),
                            "已切换提示词版本",
                          )
                        }
                      >
                        <Button
                          aria-label={`启用提示词V${item.revision}`}
                          disabled={
                            busy ||
                            dirty ||
                            composing ||
                            item.revision === current.data!.publishedRevision
                          }
                        >
                          启用此版本
                        </Button>
                      </Popconfirm>
                    </Space>
                  </div>
                </List.Item>
              )}
            />
            <Space wrap>
              <Button disabled={!before} onClick={() => setBefore(undefined)}>
                最新版本
              </Button>
              <Button
                disabled={!history.data?.nextBefore}
                onClick={() => setBefore(history.data!.nextBefore!)}
              >
                更早版本
              </Button>
            </Space>
          </>
        )}
        {selectedRevision !== undefined && (
          <div className="prompt-version-preview" aria-label="已发布版本内容">
            {revision.isError ? (
              <Alert
                type="error"
                message="版本内容暂不可用，旧预览已隐藏"
                action={
                  <Button onClick={() => void revision.refetch()}>
                    重试版本内容
                  </Button>
                }
              />
            ) : !revision.data ? (
              <Spin />
            ) : (
              <>
                <h3>V{revision.data.revision} · 系统提示词</h3>
                <pre>{revision.data.systemPrompt}</pre>
                <h3>业务提示词</h3>
                <pre>{revision.data.businessPrompt}</pre>
              </>
            )}
          </div>
        )}
      </section>
    </div>
  );
}

export default function PromptTemplates({
  onDirtyChange,
}: {
  onDirtyChange: (value: boolean) => void;
}) {
  const { modal } = App.useApp();
  const [scope, setScope] = useState("QA");
  const [dirty, setDirty] = useState(false);
  const dirtyChanged = useCallback(
    (value: boolean) => {
      setDirty(value);
      onDirtyChange(value);
    },
    [onDirtyChange],
  );
  return (
    <div className="prompt-templates-page">
      <Alert
        type="info"
        showIcon
        message="问答遵守全局知识库规则"
        description="真实模型按本轮授权资料回答并返回可核对的引用。未发布自定义问答模板时使用系统默认模板。"
      />
      <div className="prompt-scope-picker">
        <label htmlFor="prompt-scope">使用场景</label>
        <Select
          id="prompt-scope"
          aria-label="提示词使用场景"
          value={scope}
          options={[
            { value: "QA", label: "知识问答" },
            { value: "WRITING", label: "笔记写作" },
          ]}
          onChange={(next) => {
            if (dirty)
              modal.confirm({
                title: "放弃未保存的提示词修改并切换场景？",
                okText: "放弃修改并切换",
                cancelText: "继续编辑",
                onOk: () => setScope(next),
              });
            else setScope(next);
          }}
        />
      </div>
      <TemplateEditor key={scope} scope={scope} onDirtyChange={dirtyChanged} />
    </div>
  );
}
