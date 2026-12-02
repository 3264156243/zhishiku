import { lazy, Suspense, useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Drawer, Dropdown, Empty, Grid, Input, List, Modal, Popover, Spin, Tag } from "antd";
import { MenuOutlined, MoreOutlined, PlusOutlined, SendOutlined } from "@ant-design/icons";
import { api, json, streamGeneration, ApiError, isSessionChanged, type CitationLocation, type Library } from "../api";
import "./Conversations.css";
import { ConversationFeedback } from "../components/ConversationFeedback";
import { ConversationEvidence, type EvidenceAssessment } from "../components/ConversationEvidence";
import { ConversationCitation } from "../components/ConversationCitation";
import { hasPermission } from "../permissions";
import LibraryScopePicker from "../components/LibraryScopePicker";
import GenerationMonitor from "../components/GenerationMonitor";
import "../components/NoteMarkdownEditor.css";

const MarkdownPreview = lazy(() => import("../components/MarkdownPreview"));
const conversationalReplies = new Set([
  "knowledge-greeting-v1",
  "assistant-clarify-v1",
  "assistant-assistance-v1",
  "assistant-out-of-scope-v1",
  "assistant-general-v1",
]);

type Conversation = { id: number; libraryId: number; title: string; state: string; version: number; updatedAt: string; apiManaged: boolean; scopeLibraries: number[] | null };
type Evidence = { documentId: number | null; version: number | null; title: string | null; snippet: string | null; unavailable: boolean; location: CitationLocation | null; libraryId?: number | null };
type Detail = { conversation: Conversation; turns: { id: number; question: string; answer: string; engine: string; strategy: string; evidence: Evidence[]; createdAt: string; retryOfTurnId: number | null; evidenceAssessment: EvidenceAssessment; prompt: { source: string; revision: number | null }; configuration: { source: string; revision: number | null; topK: number | null }; context?: { policy: string; retainedTurns: number; omittedTurns: number; available: boolean }; answerScope: { searchedLibraries: number[]; modelLibraries: number[]; matches: Evidence[] } | null }[] };

export default function Conversations({ libraries, read, onDirtyChange, managementOnly = false }: { libraries: Library[]; read: (id: number) => void; onDirtyChange?: (value: boolean) => void; managementOnly?: boolean }) {
  const cache = useQueryClient(), { message, modal } = App.useApp();
  const screens = Grid.useBreakpoint();
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const messageArea = useRef<HTMLDivElement>(null);
  const following = useRef(true);
  const drafts = useRef(new Map<number, string>());
  const [selected, setSelected] = useState<number>();
  const [scope, setScope] = useState<number[]>([]);
  const targets = libraries.filter(library => hasPermission(library, "READ"));
  const [question, setQuestion] = useState("");
  const [draft, setDraft] = useState<{ id: number; title: string; version: number }>();
  const [busy, setBusy] = useState(false);
  const [generationActive, setGenerationActive] = useState(false);
  const [generationRequest, setGenerationRequest] = useState<{ id: number; key: string }>();
  const selectedRef = useRef(selected); selectedRef.current = selected;
  const streamConnection = useRef<AbortController | undefined>(undefined);
  const [live, setLive] = useState<{ id: number; phase: string; text: string }>();
  useEffect(() => { setLive(undefined); return () => { streamConnection.current?.abort(); }; }, [selected]);
  async function generate(id: number, path: string, payload: { requestId: string; [key: string]: unknown }) {
    const connection = new AbortController(); streamConnection.current = connection;
    setLive({ id, phase: "PREPARING", text: "" });
    try {
      await streamGeneration(path, payload, event => {
        if (selectedRef.current === id) setLive(current => !current || current.id !== id ? current :
          event.kind === "progress" ? { ...current, phase: event.phase } : { ...current, text: current.text + event.text });
      }, connection);
      return await api<Detail>(`/conversations/${id}`);
    } finally { if (streamConnection.current === connection) streamConnection.current = undefined; setLive(current => current?.id === id ? undefined : current); }
  }
  // Reuse one request identifier when retrying the same question after an uncertain network result.
  const [attempt, setAttempt] = useState<{ id: number; question: string; key: string }>();
  const [retryAttempt, setRetryAttempt] = useState<{ conversation: number; turn: number; key: string }>();
  const conversations = useQuery({ queryKey: ["conversations"], queryFn: () => api<Conversation[]>("/conversations"), refetchInterval: 5000, retry: false });
  const detail = useQuery({ queryKey: ["conversation", selected], queryFn: () => api<Detail>(`/conversations/${selected}`), enabled: !!selected, refetchInterval: 5000, retry: false });
  const visible = !conversations.isError && conversations.data?.some(c => c.id === selected);
  const current = visible && !detail.isError ? detail.data : undefined;
  const c = current?.conversation;
  const dirty = !!question.trim() || !!draft || [...drafts.current.entries()].some(([id, value]) => id !== selected && !!value.trim());
  useEffect(() => {
    onDirtyChange?.(dirty);
    return () => onDirtyChange?.(false);
  }, [dirty, onDirtyChange]);
  useEffect(() => {
    if (!dirty) return;
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = ""; };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [dirty]);
  useEffect(() => {
    if (messageArea.current && following.current) messageArea.current.scrollTop = messageArea.current.scrollHeight;
  }, [selected, current?.turns.length, live?.text, live?.phase]);
  function selectConversation(id: number) {
    if (selected !== undefined) drafts.current.set(selected, question);
    setQuestion(drafts.current.get(id) ?? "");
    setSelected(id);
    setDraft(undefined);
    setAttempt(undefined);
    setSidebarOpen(false);
    following.current = true;
  }
  const activeLibrary = c ? c.libraryId || undefined : scope.length === 1 ? scope[0] : undefined;
  const validScope = targets.length > 0 && scope.every(id => targets.some(library => library.id === id));
  function names(ids: number[]) {
    return targets.filter(library => ids.includes(library.id)).map(library => library.name).join("、");
  }
  const model = useQuery({
    queryKey: ["conversation-model", activeLibrary],
    queryFn: ({ signal }) => api<{ engine: string; simulated: boolean }>(`/conversations/model?libraryId=${activeLibrary}`, { signal }),
    enabled: activeLibrary !== undefined,
    retry: false,
  });
  async function refresh() { await Promise.all([cache.invalidateQueries({ queryKey: ["conversations"] }), cache.invalidateQueries({ queryKey: ["conversation", selected] })]); }
  async function action(work: () => Promise<unknown>) {
    setBusy(true);
    try { await work(); await refresh(); } catch (e) { if (!isSessionChanged(e)) { if ((e as Error).message === "生成已停止") message.info("生成已停止"); else message.error((e as Error).message); await refresh(); } } finally { setBusy(false); }
  }
  async function create() {
    if (managementOnly) { location.assign("/workspace/chat"); return; }
    if (!validScope) return;
    await action(async () => {
      const value = await api<Conversation>("/conversations/scoped", json("POST", { libraryIds: scope, title: "新会话" }));
      selectConversation(value.id);
    });
  }
  async function send() {
    if (!c || c.apiManaged || !question.trim()) return;
    const pending = attempt?.id === c.id && attempt.question === question.trim() ? attempt : { id: c.id, question: question.trim(), key: crypto.randomUUID() };
    following.current = true;
    setAttempt(pending);
    setGenerationRequest({ id: c.id, key: pending.key });
    try {
    await action(async () => {
      try {
        const result = await generate(c.id, `/conversations/${c.id}/turns/stream`, { version: c.version, requestId: pending.key, question: pending.question });
        drafts.current.delete(c.id);
        cache.setQueryData(["conversation", c.id], result); if (selectedRef.current === c.id) { setQuestion(""); setAttempt(undefined); }
      } catch (error) {
        if (error instanceof ApiError && [403, 404, 409, 502, 504].includes(error.status)) setAttempt(undefined);
        throw error;
      }
    });
    } finally { setGenerationRequest(undefined); }
  }
  async function update(state: string, rename = false) {
    if (!c) return;
    await action(async () => { await api(`/conversations/${c.id}`, json("PUT", { version: rename && draft?.id === c.id ? draft.version : c.version, title: rename && draft?.id === c.id ? draft.title.trim() : c.title, state })); setDraft(undefined); });
  }
  async function retryEvidence(turn: number) {
    if (!c || c.apiManaged) return;
    const pending = retryAttempt?.conversation === c.id && retryAttempt.turn === turn ? retryAttempt
      : { conversation: c.id, turn, key: crypto.randomUUID() };
    setRetryAttempt(pending);
    setGenerationRequest({ id: c.id, key: pending.key });
    try {
    await action(async () => {
      try {
        const result = await generate(c.id, `/conversations/${c.id}/turns/${turn}/retry/stream`, { version: c.version, requestId: pending.key });
        cache.setQueryData(["conversation", c.id], result); setRetryAttempt(undefined);
        message.success("已追加一轮检索，原记录和反馈仍保留");
      } catch (error) {
        if (error instanceof ApiError && [403, 404, 409, 502, 504].includes(error.status)) setRetryAttempt(undefined);
        throw error;
      }
    });
    } finally { setGenerationRequest(undefined); }
  }

  async function exportConversation() {
    if (!c) return;
    await action(async () => {
      const response = await fetch(`/api/conversations/${c.id}/export?version=${c.version}`, {
        credentials: "same-origin", cache: "no-store", referrerPolicy: "origin",
      });
      if (!response.ok) {
        if (response.status === 401) window.dispatchEvent(new Event("session-expired"));
        const error = await response.json().catch(() => ({}));
        throw new Error(error.message ?? "导出失败，请刷新后重试");
      }
      const url = URL.createObjectURL(await response.blob());
      const anchor = document.createElement("a");
      anchor.href = url;
      anchor.download = `会话-${c.id}.md`;
      anchor.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    });
  }
  function deleteConversation() {
    if (!c) return;
    modal.confirm({
      title: "删除这个会话？", content: "会话及全部消息将被删除，无法恢复。",
      okText: "删除会话", cancelText: "取消", okButtonProps: { danger: true },
      onOk: () => action(async () => {
        await api(`/conversations/${c.id}`, { method: "DELETE" });
        cache.removeQueries({ queryKey: ["conversation", c.id] });
        drafts.current.delete(c.id);
        setSelected(undefined);
        setQuestion("");
        setDraft(undefined);
      }),
    });
  }
  const sidebar = <>
    <h2>我的会话</h2>
    <LibraryScopePicker label="新会话的知识库" libraries={libraries} value={scope} onChange={setScope} />
    <Button type="primary" icon={<PlusOutlined aria-hidden />} disabled={!validScope || busy || generationActive} onClick={create}>新建会话</Button>
    <p className="conversation-hint">默认使用全部可读知识库。</p>
    <div className="conversation-list">
      {conversations.isError ? <Alert type="error" message="会话读取失败，旧内容已隐藏" action={<Button onClick={() => conversations.refetch()}>重试会话</Button>} />
        : conversations.isPending ? <Spin /> : <List dataSource={conversations.data} locale={{ emptyText: "暂无会话" }} renderItem={item => (
          <List.Item>
            <button className={item.id === selected ? "conversation-choice selected" : "conversation-choice"}
              disabled={busy || generationActive} onClick={() => selectConversation(item.id)} aria-pressed={item.id === selected}>
              <span title={item.title}>{item.title}</span>
              {item.apiManaged && <Tag>API</Tag>}{item.state === "ARCHIVED" && <Tag>已归档</Tag>}
            </button>
          </List.Item>
        )} />}
    </div>
    <Button type="text" danger disabled={busy || generationActive || !conversations.data?.length} onClick={() => modal.confirm({
      title: "清空全部个人会话？", content: "包含已失去知识库权限的会话，删除后无法恢复。",
      okText: "清空我的会话", cancelText: "取消", okButtonProps: { danger: true },
      onOk: () => action(async () => {
        await api("/conversations", { method: "DELETE" });
        drafts.current.clear();
        setSelected(undefined); setQuestion(""); setDraft(undefined);
        cache.removeQueries({ queryKey: ["conversation"] });
      }),
    })}>清空我的会话</Button>
  </>;
  return (
    <div className="conversation-page">
      <div className="conversation-layout">
        {screens.md ? <aside className="conversation-sidebar" aria-label="我的会话">{sidebar}</aside>
          : <Drawer title="会话列表" open={sidebarOpen} onClose={() => setSidebarOpen(false)} width="min(320px, 100vw)">
              <aside className="conversation-sidebar" aria-label="我的会话">{sidebar}</aside>
            </Drawer>}
        <section className="conversation-main" aria-label="会话内容" aria-busy={busy}>
          <header className="conversation-toolbar">
            {!screens.md && <Button type="text" icon={<MenuOutlined aria-hidden />} aria-label="打开会话列表" onClick={() => setSidebarOpen(true)} />}
            <div className="conversation-title">
              <h2>{c?.title ?? (managementOnly ? "会话管理" : "知识问答")}</h2>
              {c && <p className="conversation-scope">
                {c.scopeLibraries === null ? names([c.libraryId]) || "当前授权知识库"
                  : c.scopeLibraries.length === 0 ? "全部可读知识库" : names(c.scopeLibraries) || "所选知识库当前不可读"}
                {c.state === "ARCHIVED" && " · 已归档，只读"}
              </p>}
            </div>
            {c && managementOnly && <Button href={`/workspace/chat/${c.id}`}>在助手中打开</Button>}
            {c && <Dropdown trigger={["click"]} menu={{
              items: [
                { key: "rename", label: "重命名会话", disabled: busy || generationActive },
                { key: "archive", label: c.state === "ACTIVE" ? "归档会话" : "恢复会话", disabled: busy || generationActive },
                { key: "export", label: "导出会话", disabled: busy },
                { type: "divider" },
                { key: "delete", label: "删除会话", danger: true, disabled: busy || generationActive },
              ],
              onClick: ({ key }) => {
                if (key === "rename") setDraft({ id: c.id, title: c.title, version: c.version });
                if (key === "archive") void update(c.state === "ACTIVE" ? "ARCHIVED" : "ACTIVE");
                if (key === "export") void exportConversation();
                if (key === "delete") deleteConversation();
              },
            }}><Button type="text" icon={<MoreOutlined aria-hidden />} aria-label="会话操作" /></Dropdown>}
          </header>
          {detail.isError && visible ? <div className="conversation-placeholder"><Alert type="error" message="会话当前不可用，历史内容已隐藏" action={<Button onClick={() => detail.refetch()}>重试内容</Button>} /></div>
            : !selected || !visible ? <div className="conversation-placeholder"><Empty description="选择一个会话，或新建会话开始">
                <Button type="primary" disabled={!validScope || busy} onClick={create}>开始问答</Button>
              </Empty></div>
            : !current ? <div className="conversation-placeholder"><Spin /></div> : <>
              {c!.apiManaged && <Alert type="info" message="API 会话，请使用创建该会话的凭据继续提问。" />}
              <div className="conversation-turns" ref={messageArea} role="region" aria-label="对话消息"
                onScroll={event => {
                  const node = event.currentTarget;
                  following.current = node.scrollHeight - node.scrollTop - node.clientHeight < 80;
                }}>
                {!current.turns.length && <div className="conversation-placeholder"><Empty description={c!.apiManaged ? "等待 API 提交第一个问题" : "说说你想了解什么，或者要找哪份文件"} /></div>}
                {current.turns.map(turn => {
                  const needsSources = !conversationalReplies.has(turn.strategy);
                  const fileLookup = turn.strategy === "assistant-find-document-v1";
                  const general = turn.strategy === "assistant-general-v1";
                  const cited = turn.evidence.some(evidence => !evidence.unavailable);
                  const grounded = !fileLookup && cited && turn.engine !== "mock-v1"
                    && ["BUILTIN", "PUBLISHED"].includes(turn.prompt.source);
                  return (
                  <article className="conversation-turn" key={turn.id}>
                    <div className="conversation-question" aria-label="我的问题"><h3>{turn.question}</h3></div>
                    <div className="conversation-answer" aria-label="AI 回答">
                      <div className="conversation-answer-heading"><strong>知识助手</strong>
                        {general && <Tag>AI 通用知识</Tag>}
                        {grounded && <Tag>知识库资料</Tag>}
                        <time dateTime={turn.createdAt}>{new Date(turn.createdAt).toLocaleTimeString("zh-CN", { hour: "2-digit", minute: "2-digit" })}</time>
                      </div>
                      <Suspense fallback={<p>{turn.answer}</p>}><MarkdownPreview content={turn.answer} label="回答正文" /></Suspense>
                      {needsSources && cited && (
                        <div className={fileLookup ? "conversation-sources conversation-sources--files" : "conversation-sources"}>
                          <span>{fileLookup ? "打开文件" : "核对原文"}</span>
                          <ul className="conversation-evidence" aria-label="原文来源">
                            {turn.evidence.map((evidence, index) => !evidence.unavailable && (
                              <li key={index}>
                                <ConversationCitation conversation={c!.id} turn={turn.id} index={index} title={evidence.title!} location={evidence.location} fileLookup={fileLookup}
                                  canDownload={hasPermission(libraries.find(library => library.id === (evidence.libraryId ?? c!.libraryId)), "DOWNLOAD")} />
                              </li>
                            ))}
                          </ul>
                        </div>
                      )}
                      {needsSources && <div className="conversation-turn-tools">
                        {turn.evidenceAssessment.state !== "NO_EVIDENCE" && <Popover trigger="click" placement="topLeft" content={<div className="conversation-tool-content">
                          <p>{turn.prompt.source === "NOT_CALLED" ? "本轮未生成业务回答" : turn.engine === "mock-v1" ? "模拟模型" : turn.engine}</p>
                          <p>检索策略 {turn.strategy}</p>
                          <p>{turn.prompt.source === "PUBLISHED" ? `提示词 V${turn.prompt.revision}` : turn.prompt.source === "BUILTIN" ? `系统默认模板 V${turn.prompt.revision}` : "未记录提示词版本"}</p>
                          <p>{turn.configuration.source === "NOT_RECORDED" ? "历史检索配置未采集" : `最多使用 ${turn.configuration.topK} 份资料`}</p>
                          {turn.context && (turn.context.retainedTurns > 0 || turn.context.omittedTurns > 0) && (
                            <p>{turn.context.available
                              ? `保留 ${turn.context.retainedTurns} 轮前问，省略 ${turn.context.omittedTurns} 轮`
                              : "上下文来源已变化"}</p>
                          )}
                          {turn.answerScope && <>
                            <p>检索范围 {names(turn.answerScope.searchedLibraries) || "当前没有可读库"}</p>
                            <p>可用于外部模型 {names(turn.answerScope.modelLibraries) || "无"}</p>
                          </>}
                        </div>}><Button size="small" type="text">检索信息</Button></Popover>}
                        {(turn.evidenceAssessment.state !== "NO_EVIDENCE" || !c!.apiManaged) && <details>
                          <summary>{managementOnly ? "检索记录与资料摘录" : turn.evidenceAssessment.state === "NO_EVIDENCE" ? "调整问题或重试" : "资料摘录与重试"}</summary>
                          {turn.evidence.some(evidence => !evidence.unavailable && evidence.snippet) && (
                            <ul className="conversation-excerpts" aria-label="资料摘录">
                              {turn.evidence.map((evidence, index) => !evidence.unavailable && evidence.snippet && (
                                <li key={index}><strong>{evidence.title}</strong><p>{evidence.snippet}</p></li>
                              ))}
                            </ul>
                          )}
                          <ConversationEvidence assessment={turn.evidenceAssessment}
                            retryOf={turn.retryOfTurnId ? current.turns.findIndex(item => item.id === turn.retryOfTurnId) + 1 : undefined}
                            disabled={busy || generationActive || c!.state !== "ACTIVE" || current.turns.length >= 50}
                            retry={c!.apiManaged || managementOnly ? undefined : () => void retryEvidence(turn.id)}
                            edit={c!.apiManaged || managementOnly ? undefined : () => {
                              if (question.trim() && question.trim() !== turn.question) { message.info("输入区已有问题，请先发送或清空后再载入"); return; }
                              setQuestion(turn.question);
                              document.getElementById("conversation-question")?.focus();
                            }} />
                        </details>}
                        <Popover trigger="click" placement="topLeft" content={<div className="conversation-tool-content">
                          <ConversationFeedback key={`feedback-${c!.id}-${turn.id}`} conversation={c!.id} turn={turn.id}
                            available={!turn.evidence.some(item => item.unavailable)} readOnly={c!.state !== "ACTIVE"} />
                        </div>}><Button size="small" type="text">评价回答</Button></Popover>
                        {c!.libraryId > 0 && turn.engine === "mock-v1" && (
                          <Button size="small" type="text" disabled={busy || turn.evidence.some(item => item.unavailable)} onClick={() => action(async () => {
                            const note = await api<{ id: number }>(`/conversations/${c!.id}/turns/${turn.id}/note`, json("POST", { version: c!.version }));
                            await cache.invalidateQueries({ queryKey: ["notes"] });
                            message.success(`已保存到“我的笔记”（笔记编号 ${note.id}）`);
                          })}>保存为笔记</Button>
                        )}
                      </div>}
                    </div>
                  </article>
                  );
                })}
                {live?.id === c!.id && <div className="conversation-live" aria-busy="true">
                  {attempt?.id === c!.id && <div className="conversation-question"><h3>{attempt.question}</h3></div>}
                  <span role="status" aria-live="polite">{live.phase === "PREPARING" ? "正在处理你的问题…" : live.phase === "GENERATING" ? "正在整理回答…" : "正在核对回答…"}</span>
                  {live.text && <p>{live.text}</p>}
                </div>}
              </div>
              {!c!.apiManaged && !managementOnly && <div className="conversation-composer">
                <div className="conversation-composer-meta">
                  <GenerationMonitor key={c!.id} conversation={c!.id} pending={generationRequest?.id === c!.id ? generationRequest.key : undefined}
                    onActiveChange={setGenerationActive} onChanged={refresh} />
                  <small>{current.turns.length}/50 轮{model.data?.simulated && !model.isError && " · 模拟回答"}</small>
                </div>
                <label className="conversation-input-label" htmlFor="conversation-question">问题或检索关键词</label>
                <Input.TextArea id="conversation-question" value={question} maxLength={256} showCount autoSize={{ minRows: 2, maxRows: 4 }}
                  disabled={busy || generationActive || c!.state !== "ACTIVE" || current.turns.length >= 50}
                  onChange={event => setQuestion(event.target.value)}
                  onKeyDown={event => {
                    if (event.key === "Enter" && (event.ctrlKey || event.metaKey) && !event.nativeEvent.isComposing) {
                      event.preventDefault();
                      if (!busy && !generationActive && c!.state === "ACTIVE" && current.turns.length < 50) void send();
                    }
                  }}
                  placeholder={current.turns.at(-1)?.strategy === "assistant-clarify-v1"
                    ? "补充助手需要的信息，继续对话"
                    : "例如：出差住宿费能报销多少？"} />
                <div className="conversation-send-row"><small>Ctrl / ⌘ + Enter 发送</small>
                  <Button type="primary" icon={<SendOutlined aria-hidden />} loading={busy}
                    disabled={!question.trim() || generationActive || c!.state !== "ACTIVE" || current.turns.length >= 50} onClick={send}>发送问题</Button>
                </div>
              </div>}
            </>}
        </section>
      </div>
      <Modal title="重命名会话" open={!!draft && draft.id === c?.id} onCancel={() => setDraft(undefined)} onOk={() => void update(c!.state, true)}
        okText="保存名称" cancelText="取消" confirmLoading={busy} okButtonProps={{ disabled: !draft?.title.trim() }} destroyOnHidden>
        <Input aria-label="会话名称" value={draft?.title ?? ""} maxLength={100} autoFocus
          onChange={event => setDraft(current => current ? { ...current, title: event.target.value } : current)} />
      </Modal>
    </div>
  );
}
