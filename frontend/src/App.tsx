import DocumentReader from "./components/DocumentReader";
import LibraryPermissions from "./components/LibraryPermissions";
import LibraryManagement from "./pages/LibraryManagement";
import AccessRequests from "./pages/AccessRequests";
import UserGroups from "./pages/UserGroups";
import Statistics from "./pages/Statistics";
import KnowledgeQuality from "./pages/KnowledgeQuality";
import { NotificationCenter, WorkspaceDashboard } from "./components/WorkspaceOverview";
import ThemeSwitcher from "./components/ThemeSwitcher";
import { hasPermission } from "./permissions";
import "./workspace-shell.css";
import Conversations from "./pages/Conversations";
import PromptTemplates from "./pages/PromptTemplates";
import ModelConfiguration from "./pages/ModelConfiguration";
import ModelUsage from "./pages/ModelUsage";
import ApiCredentials from "./pages/ApiCredentials";
import Webhooks from "./pages/Webhooks";
import Connectors from "./pages/Connectors";
import LibraryGrid from "./components/LibraryGrid";
import Notes from "./pages/Notes";
import Users from "./pages/Users";
import Audit from "./pages/Audit";
import Organization from "./pages/Organization";
import RecycleBin from "./pages/RecycleBin";
import AccountSecurity from "./components/AccountSecurity";
import LibraryActions from "./components/LibraryActions";
import DepartmentSharing from "./components/DepartmentSharing";
import ReviewCenter from "./pages/ReviewCenter";
import { ReviewGuidance, ReviewReject } from "./components/ReviewControls";
import { ReviewSubmit, ReviewDecision, ReviewProcess } from "./components/ReviewWorkflow";
import CommentMentions from "./pages/CommentMentions";
import SharedDocument from "./components/SharedDocument";
import { CitationReader } from "./components/ConversationCitation";
import UploadPanel from "./components/UploadPanel";
import {
  LibraryClassification,
  folderOptions,
} from "./components/Classification";
import type { Folder, LibraryTag } from "./components/Classification";
import type { SearchMatch } from "./components/SourceViewer";
import Tasks from "./pages/Tasks";
import Search from "./pages/Search";
import GovernanceTasks from "./pages/GovernanceTasks";
import { statuses, parseStates } from "./labels";
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  App as AntApp,
  Alert,
  Avatar,
  Button,
  Drawer,
  Dropdown,
  Empty,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Table,
  Tag,
} from "antd";
import {
  MessageOutlined,
  AuditOutlined,
  BellOutlined,
  DeleteOutlined,
  ApartmentOutlined,
  BookOutlined,
  FileTextOutlined,
  FolderOpenOutlined,
  HomeOutlined,
  LogoutOutlined,
  PlusOutlined,
  SafetyCertificateOutlined,
  SearchOutlined,
  TeamOutlined,
} from "@ant-design/icons";
import { api, json, refreshCsrf, resetApiSession, isSessionChanged } from "./api";
import { libraryNameRule } from "./libraryName";
import type { Department, Document, Library, LibraryCreationOptions, User } from "./api";

const nav = [
  { id: "home", label: "工作台", icon: <HomeOutlined aria-hidden /> },
  {
    id: "libraries",
    label: "知识库",
    icon: <FolderOpenOutlined aria-hidden />,
  },
  { id: "search", label: "搜索资料", icon: <SearchOutlined aria-hidden /> },
  { id: "chat", label: "知识问答", icon: <MessageOutlined aria-hidden /> },
  { id: "conversationManagement", label: "会话管理", icon: <MessageOutlined aria-hidden /> },
  { id: "notes", label: "我的笔记", icon: <FileTextOutlined aria-hidden /> },
  { id: "tasks", label: "处理任务", icon: <FileTextOutlined aria-hidden /> },
  { id: "governance", label: "治理待办", icon: <BellOutlined aria-hidden /> },
  { id: "reviews", label: "审核中心", icon: <AuditOutlined aria-hidden /> },
  { id: "accessRequests", label: "访问申请", icon: <SafetyCertificateOutlined aria-hidden /> },
  { id: "commentMentions", label: "提及通知", icon: <BellOutlined aria-hidden /> },
  { id: "apiCredentials", label: "API 凭据", icon: <SafetyCertificateOutlined aria-hidden /> },
];

function citationFromHash(hash: string) {
  const match = /^#citation=([1-9][0-9]*)\/([1-9][0-9]*)\/(0|[1-9][0-9]*)$/.exec(hash);
  if (!match) return undefined;
  const [conversation, turn, index] = match.slice(1).map(Number);
  if (![conversation, turn, index].every(Number.isSafeInteger)) return undefined;
  return { conversation, turn, index };
}

export default function App() {
  const cache = useQueryClient();
  const { message, modal } = AntApp.useApp();
  const managementEntry = /^\/admin(?:\/|$)/.test(location.pathname);
  const [user, setUser] = useState<User | null>();
  const [shareToken, setShareToken] = useState(() =>
    location.hash.startsWith("#share=") ? location.hash.slice(7) : undefined,
  );
  const [citationLink, setCitationLink] = useState(() => citationFromHash(location.hash));
  const acceptedHash = useRef(location.hash);
  function closeLinkedView() {
    history.replaceState(history.state, "", location.pathname + location.search);
    acceptedHash.current = "";
    setShareToken(undefined);
    setCitationLink(undefined);
    setReader(undefined);
    setPage(managementEntry ? "reviews" : "home");
  }
  const requestedPage = managementEntry ? new URLSearchParams(location.search).get("page") : null;
  const [page, setPage] = useState(requestedPage === "connectors" || requestedPage === "accessRequests" ? requestedPage : managementEntry ? "reviews" : "home");
  const [reviewView, setReviewView] = useState<"incoming" | "mine">("incoming");
  const [libraryId, setLibraryId] = useState<number>();
  const [loginError, setLoginError] = useState("");
  const [busy, setBusy] = useState(false);
  const [createOpen, setCreateOpen] = useState(false);
  const [membersOpen, setMembersOpen] = useState(false);
  const [reader, setReader] = useState<Document>();
  const [readerReturn, setReaderReturn] = useState<{ id: number; revision: number }>();
  const [readerSession, setReaderSession] = useState(0);
  // A stable portal keeps notification requests alive while the same controls move between views.
  const [toolbarHost] = useState(() => { const node = window.document.createElement("div"); node.className = "workspace-actions-host"; return node; });
  const workspaceToolbar = useRef<HTMLDivElement>(null);
  const readerToolbar = useRef<HTMLDivElement>(null);
  useLayoutEffect(() => {
    const slot = reader ? readerToolbar.current : workspaceToolbar.current;
    if (slot && toolbarHost.parentElement !== slot) slot.appendChild(toolbarHost);
  }, [reader?.id, readerSession, user?.id, toolbarHost]);

  const readerRequest = useRef<AbortController | null>(null);
  const cancelReaderRequest = useCallback(() => {
    readerRequest.current?.abort();
    readerRequest.current = null;
  }, []);
  useEffect(() => cancelReaderRequest, [user?.id, cancelReaderRequest]);
  const applyReaderRefresh = useCallback((value: Document) => {
    setReader((current) =>
      current?.id === value.id && current.version <= value.version ? value : current,
    );
  }, []);
  const closeOpenReader = useCallback((id: number) => {
    cancelReaderRequest();
    setReader((current) => current?.id === id ? undefined : current);
  }, [cancelReaderRequest]);
  const [readerSearchMatch, setReaderSearchMatch] = useState<SearchMatch>();
  const [readerRevision, setReaderRevision] = useState(0);
  const [commentTarget, setCommentTarget] = useState<number>();
  const [form] = Form.useForm();
  const creationType = Form.useWatch("libraryType", form);
  const enterpriseVisibility = Form.useWatch("visibility", form);
  const [notesDirty, setNotesDirty] = useState(false);
  const [chatDirty, setChatDirty] = useState(false);
  const [promptsDirty, setPromptsDirty] = useState(false);
  const [configurationDirty, setConfigurationDirty] = useState(false);
  const [credentialsDirty, setCredentialsDirty] = useState(false);
  const [accessDirty, setAccessDirty] = useState(false);
  const [groupsDirty, setGroupsDirty] = useState(false);
  const [qualityDirty, setQualityDirty] = useState(false);
  const [governanceDirty, setGovernanceDirty] = useState(false);
  const [accessTarget, setAccessTarget] = useState<{ view: "mine" | "incoming"; libraryId?: number; requestId?: number; generation: number }>({ view: requestedPage === "accessRequests" ? "incoming" : "mine", generation: 0 });
  const readerDrafts = useRef(new Set<string>());
  const [readerDirty, setReaderDirty] = useState(false);
  useEffect(() => {
    const changed = (event: Event) => {
      const detail = (event as CustomEvent<{ documentId: number; source: string; dirty: boolean }>).detail;
      if (!detail || !Number.isSafeInteger(detail.documentId) || !["revision", "annotations", "comments", "retention-hold", "metadata", "review-workflow"].includes(detail.source)) return;
      const key = `${detail.documentId}:${detail.source}`;
      if (detail.dirty) readerDrafts.current.add(key); else readerDrafts.current.delete(key);
      setReaderDirty(readerDrafts.current.size > 0);
    };
    window.addEventListener("knowledge-reader-dirty", changed);
    return () => window.removeEventListener("knowledge-reader-dirty", changed);
  }, []);
  useEffect(() => {
    const onHash = () => {
      const incoming = location.hash;
      const accept = () => {
        acceptedHash.current = incoming;
        setShareToken(incoming.startsWith("#share=") ? incoming.slice(7) : undefined);
        setCitationLink(citationFromHash(incoming));
      };
      if (readerDrafts.current.size || chatDirty || accessDirty || groupsDirty || qualityDirty || governanceDirty || notesDirty || promptsDirty || configurationDirty || credentialsDirty) modal.confirm({ title: "当前修改尚未保存，确定打开链接？", zIndex:1800, okText: "放弃修改并打开", cancelText: "继续编辑", onOk: accept,
        onCancel: () => history.replaceState(history.state, "", location.pathname + location.search + acceptedHash.current) });
      else accept();
    };
    window.addEventListener("hashchange", onHash);
    return () => window.removeEventListener("hashchange", onHash);
  }, [chatDirty, accessDirty, groupsDirty, qualityDirty, governanceDirty, notesDirty, promptsDirty, configurationDirty, credentialsDirty]);
  function requestReaderClose() {
    const close = () => {
      if (readerReturn) {
        setReaderReturn(undefined);
        void read(readerReturn.id, undefined, undefined, undefined, readerReturn.revision, undefined, true);
        return;
      }
      cancelReaderRequest();
      setReader(undefined);
    };
    if (readerDrafts.current.size) modal.confirm({ title: "当前修改尚未保存，确定关闭资料？", zIndex:1800, content: "关闭将放弃当前尚未提交的修改。", okText: "放弃修改并关闭", cancelText: "继续编辑", onOk: close });
    else close();
  }

  const [securityOpen, setSecurityOpen] = useState(false);
  const [folderFilter, setFolderFilter] = useState<number>();
  const [tagFilter, setTagFilter] = useState<number>();
  useEffect(() => {
    setFolderFilter(undefined);
    setTagFilter(undefined);
  }, [libraryId]);
  useEffect(() => {
    if (user?.mustChangePassword) setSecurityOpen(true);
  }, [user?.mustChangePassword]);
  async function navigate(next: string, commit?: () => void, signal?: AbortSignal): Promise<boolean> {
    if (signal?.aborted) return false;
    const dirty = readerDirty || (page === "conversationManagement" && chatDirty && next !== "conversationManagement") || (page === "notes" && notesDirty && next !== "notes") || (page === "prompts" && promptsDirty && next !== "prompts") || (page === "configuration" && configurationDirty && next !== "configuration") || (page === "apiCredentials" && credentialsDirty && next !== "apiCredentials") || (page === "accessRequests" && accessDirty) || (page === "userGroups" && groupsDirty) || (page === "quality" && qualityDirty) || (page === "governance" && governanceDirty);
    if (dirty) {
      const discard = await new Promise<boolean>(resolve => modal.confirm({ title: "当前修改尚未保存，确定离开？", zIndex:1800, content: "离开将放弃当前未保存的修改。", okText: "放弃修改并离开", cancelText: "继续编辑", onOk: () => resolve(true), onCancel: () => resolve(false) }));
      if (!discard || signal?.aborted) return false;
    }
    cancelReaderRequest();
    if (next === "chat") { location.assign("/workspace/chat"); return true; }
    if (next === "reviews" || next === "reviewsMine") setReviewView(next === "reviewsMine" ? "mine" : "incoming");
    setPage(next === "reviewsMine" ? "reviews" : next);
    setReader(undefined);
    commit?.();
    return true;
  }
  function openAccessRequests(view: "mine" | "incoming", libraryId?: number, requestId?: number, signal?: AbortSignal) {
    return navigate("accessRequests", () => setAccessTarget(current => ({ view, libraryId, requestId, generation: current.generation + 1 })), signal);
  }

  useEffect(() => {
    api<User>("/auth/me")
      .then(setUser)
      .catch(error => { if (!isSessionChanged(error)) setUser(null); });
    const expired = () => {
      resetApiSession();
      cancelReaderRequest();
      setUser(null);
      setReader(undefined);
      setSecurityOpen(false);
      setMembersOpen(false);
      cache.clear();
    };
    window.addEventListener("session-expired", expired);
    return () => window.removeEventListener("session-expired", expired);
  }, [cache, cancelReaderRequest]);

  const managementDenied = managementEntry && !!user && user.systemRole !== "ADMIN";
  const inWorkspace = !!user && !managementDenied && !user.mustChangePassword && shareToken === undefined && citationLink === undefined;
  const creationOptions = useQuery({
    queryKey: ["library-creation-options", user?.id],
    queryFn: ({ signal }) => api<LibraryCreationOptions>("/libraries/creation-options", { signal }),
    enabled: inWorkspace && createOpen && user?.systemRole === "ADMIN",
    retry: false,
  });
  const departmentCreation = !creationOptions.isError && user?.systemRole === "ADMIN"
    ? creationOptions.data?.types.find(option => option.libraryType === "DEPARTMENT" &&
        option.visibilities.includes("DEPARTMENT_MEMBERS") && option.departmentIds.length > 0)
    : undefined;
  const enterpriseCreation = !creationOptions.isError && user?.systemRole === "ADMIN"
    ? creationOptions.data?.types.find(option => option.libraryType === "ENTERPRISE")
    : undefined;
  const enterpriseScopes = [
    { value: "EXPLICIT_MEMBERS", label: "仅授权成员" },
    { value: "ENTERPRISE_MEMBERS", label: "全企业员工" },
  ].filter(scope => enterpriseCreation?.visibilities.includes(scope.value));
  const departments = useQuery({
    queryKey: ["library-creation-departments", user?.id],
    queryFn: ({ signal }) => api<Department[]>("/admin/departments", { signal }),
    enabled: inWorkspace && createOpen && !!departmentCreation && creationType === "DEPARTMENT",
    retry: false,
  });
  const auditScopes = useQuery({ queryKey: ["audit-scopes", user?.id], queryFn: () => api<{id: number; name: string}[]>("/audit/libraries"), enabled: inWorkspace, refetchInterval: inWorkspace ? 5000 : false, retry: false });
  const libraries = useQuery({
    queryKey: ["libraries"],
    queryFn: () => api<Library[]>("/libraries"),
    enabled: inWorkspace,
    refetchInterval: inWorkspace ? 5000 : false,
  });
  const selected = libraries.isError ? undefined : libraries.data?.find((x) => x.id === libraryId);
  const documents = useQuery({
    queryKey: ["documents", libraryId, folderFilter, tagFilter],
    queryFn: () => {
      const parameters = new URLSearchParams();
      if (folderFilter !== undefined)
        parameters.set("folder", String(folderFilter));
      if (tagFilter !== undefined) parameters.set("tag", String(tagFilter));
      return api<Document[]>(`/libraries/${libraryId}/documents?${parameters}`);
    },
    enabled: inWorkspace && !!selected,
    refetchInterval: page === "libraries" ? 3000 : false,
  });
  const folders = useQuery({
    queryKey: ["folders", libraryId],
    queryFn: () => api<Folder[]>(`/libraries/${libraryId}/folders`),
    enabled: inWorkspace && !!selected,
  });
  const tags = useQuery({
    queryKey: ["tags", libraryId],
    queryFn: () => api<LibraryTag[]>(`/libraries/${libraryId}/tags`),
    enabled: inWorkspace && !!selected,
  });

  async function run(action: () => Promise<unknown>, success?: string) {
    setBusy(true);
    try {
      await action();
      if (success) message.success(success);
      await cache.invalidateQueries();
      return true;
    } catch (e) {
      message.error(e instanceof Error ? e.message : "操作失败");
      return false;
    } finally {
      setBusy(false);
    }
  }
  async function read(id: number, comment?: number, signal?: AbortSignal, match?: SearchMatch, revision = 0,
    returnTo?: { id: number; revision: number }, confirmedLeave = false) {
    if (!confirmedLeave && readerDrafts.current.size) {
      const leave = await new Promise<boolean>(resolve => modal.confirm({ title: "当前修改尚未保存，确定切换资料？", zIndex:1800, okText: "放弃修改并切换", cancelText: "继续编辑", onOk: () => resolve(true), onCancel: () => resolve(false) }));
      if (!leave) { if (signal || comment !== undefined) throw new DOMException("打开已取消", "AbortError"); return; }
    }
    cancelReaderRequest();
    const controller = new AbortController();
    readerRequest.current = controller;
    const combinedSignal = signal ? AbortSignal.any([controller.signal, signal]) : controller.signal;
    try {
      const value = await api<Document>(`/documents/${id}`, { signal: combinedSignal });
      if (combinedSignal.aborted || readerRequest.current !== controller) throw new DOMException("打开已取消", "AbortError");
      setReaderSession(current => current + 1);
      setCommentTarget(comment);
      setReaderSearchMatch(match);
      setReaderRevision(revision);
      setReaderReturn(returnTo);
      setReader(value);
    } catch (e) {
      if (comment !== undefined || signal !== undefined) throw e;
      if (combinedSignal.aborted) return;
      message.error((e as Error).message);
    } finally {
      if (readerRequest.current === controller) readerRequest.current = null;
    }
  }
  useEffect(() => {
    if (!reader || !inWorkspace) return;
    let active = true;
    const timer = setInterval(() => {
      api<Document>(`/documents/${reader.id}`)
        .then((value) => {
          if (active) applyReaderRefresh(value);
        })
        .catch(() => {
          if (active) closeOpenReader(reader.id);
        });
    }, ["QUEUED", "RUNNING", "RETRY_WAIT"].includes(reader.parseState ?? "") ? 2000 : 5000);
    return () => {
      active = false;
      clearInterval(timer);
    };
  }, [reader?.id, reader?.parseState, inWorkspace, applyReaderRefresh, closeOpenReader]);
  function logout() {
    const finish = () =>
      run(async () => {
        await api("/auth/logout", { method: "POST" });
        resetApiSession();
        cancelReaderRequest();
        cache.clear();
        setUser(null);
        setReader(undefined);
      }, "已退出登录");
    if (readerDirty || chatDirty || notesDirty || promptsDirty || configurationDirty || credentialsDirty || accessDirty || groupsDirty || qualityDirty || governanceDirty)
      modal.confirm({
        title: "当前修改尚未保存，确定退出？",
        content: "退出将放弃当前未保存的修改。",
        okText: "放弃修改并退出",
        cancelText: "继续编辑",
        onOk: finish,
      });
    else void finish();
  }
  async function transition(action: string, reason?: string, reviewerId?: number) {
    if (!reader) return false;
    return run(
      async () => {
        await api(
          `/documents/${reader.id}/transition`,
          json("POST", { action, reason, reviewerId, version: reader.version }),
        );
        applyReaderRefresh(await api<Document>(`/documents/${reader.id}`));
      },
      action === "submit"
        ? "已提交审核"
        : action === "approve" || action === "publish"
          ? "已发布"
          : "已退回草稿",
    );
  }
  const columns = [
    {
      title: "文档名称",
      dataIndex: "title",
      render: (value: string, row: Document) => (
        <Button
          type="link"
          className="document-link"
          icon={<FileTextOutlined aria-hidden />}
          onClick={() => read(row.id)}
        >
          {value}
        </Button>
      ),
    },
    {
      title: "状态",
      dataIndex: "status",
      render: (value: string) => (
        <Tag
          color={
            value === "PUBLISHED"
              ? "green"
              : value === "PENDING"
                ? "gold"
                : "default"
          }
        >
          {statuses[value]}
        </Tag>
      ),
    },
    {
      title: "文档处理",
      dataIndex: "parseState",
      render: (value: string) => (
        <Tag
          color={
            value === "FAILED" ? "red" : value === "READY" ? "green" : "default"
          }
        >
          {parseStates[value] ?? value}
        </Tag>
      ),
    },
    {
      title: "大小",
      dataIndex: "byteSize",
      render: (value: number) => `${(value / 1024).toFixed(1)} KB`,
    },
  ];
  if (user === undefined)
    return (
      <div className="loading">
        <Spin size="large" tip="正在连接知识空间…">
          <div style={{ height: 60 }} />
        </Spin>
      </div>
    );
  if (!user)
    return (
      <div className="login-layout">
        <section className="login-story">
          <div className="brand">
            <span className="brand-symbol">
              <BookOutlined aria-hidden />
            </span>
            知序
          </div>
          <h1>
            让企业知识，
            <br />
            有序流动。
          </h1>
          <p>
            从资料到知识，从查找到理解。
            <br />
            在受控的空间里，沉淀每一份经验。
          </p>
          <div className="login-foot">
            <SafetyCertificateOutlined aria-hidden /> 企业知识空间
          </div>
        </section>
        <section className="login-panel">
          <ThemeSwitcher className="login-theme" />
          <div className="login-box">
            <h2>登录工作空间</h2>
            {shareToken !== undefined && <p className="muted">请使用分享人指定的企业账号登录</p>}
            {citationLink && <p className="muted">请使用导出此会话的账号登录</p>}
            {loginError && (
              <Alert
                type="error"
                showIcon
                message={loginError}
                style={{ marginBottom: 20 }}
              />
            )}
            <Form
              layout="vertical"
              onFinish={async (values) => {
                setBusy(true);
                setLoginError("");
                try {
                  await refreshCsrf();
                  await api("/auth/login", {
                    method: "POST",
                    body: new URLSearchParams(values),
                  });
                  resetApiSession();
                  await refreshCsrf();
                  cache.clear();
                  setUser(await api<User>("/auth/me"));
                  setPage(managementEntry ? "reviews" : "home");
                  setLibraryId(undefined);
                } catch (e) {
                  setLoginError((e as Error).message);
                } finally {
                  setBusy(false);
                }
              }}
            >
              <Form.Item
                label="账号"
                name="username"
                rules={[{ required: true, message: "请输入账号" }]}
              >
                <Input
                  size="large"
                  autoComplete="username"
                  placeholder="请输入企业账号"
                />
              </Form.Item>
              <Form.Item
                label="密码"
                name="password"
                rules={[{ required: true, message: "请输入密码" }]}
              >
                <Input.Password
                  size="large"
                  autoComplete="current-password"
                  placeholder="请输入密码"
                />
              </Form.Item>
              <Button
                type="primary"
                size="large"
                block
                htmlType="submit"
                loading={busy}
              >
                登录
              </Button>
            </Form>
            <p className="login-help">账号无法使用？请联系企业账号管理员。</p>
          </div>
        </section>
      </div>
    );

  if (managementDenied) {
    return (
      <main className="shared-document">
        <Alert showIcon type="warning" message="此账号无权进入管理后台" />
        <Space wrap>
          <Button href="/workspace" type="primary">返回员工工作台</Button>
          <Button onClick={logout} loading={busy}>切换账号</Button>
        </Space>
      </main>
    );
  }

  if (shareToken !== undefined && !user.mustChangePassword) {
    return (
      <SharedDocument
        key={`${user.id}:${shareToken}`}
        token={shareToken}
        accountName={user.username}
        onClose={closeLinkedView}
        onLogout={logout}
      />
    );
  }

  if (citationLink && !user.mustChangePassword) {
    return (
      <main className="shared-document">
        <header className="shared-document-header">
          <strong>引用原文</strong>
          <Space wrap>
            <Button onClick={closeLinkedView}>返回工作台</Button>
            <Button onClick={logout}>切换账号</Button>
          </Space>
        </header>
        <div className="shared-document-body">
          <CitationReader
            key={`${user.id}:${citationLink.conversation}:${citationLink.turn}:${citationLink.index}`}
            {...citationLink}
            canDownload={false}
          />
        </div>
      </main>
    );
  }

  const navigation = [
    ...nav,
    { id: "libraryManagement", label: "知识库管理", icon: <TeamOutlined aria-hidden /> },
    { id: "statistics", label: "知识统计", icon: <AuditOutlined aria-hidden /> },
    { id: "quality", label: "知识质量", icon: <FileTextOutlined aria-hidden /> },
    { id: "recycle", label: "回收站", icon: <DeleteOutlined aria-hidden /> },
    ...(user.systemRole !== "ADMIN" && !auditScopes.isError && (auditScopes.data?.length ?? 0) > 0 ? [{id: "audit", label: "操作审计", icon: <AuditOutlined aria-hidden />}]: []),
    ...(user.systemRole === "ADMIN"
      ? [
          { id: "userGroups", label: "用户组", icon: <TeamOutlined aria-hidden /> },
          {
            id: "organization",
            label: "组织架构",
            icon: <ApartmentOutlined aria-hidden />,
          },
          {
            id: "users",
            label: "账号管理",
            icon: <TeamOutlined aria-hidden />,
          },
          {
            id: "audit",
            label: "操作审计",
            icon: <AuditOutlined aria-hidden />,
          },
          { id: "prompts", label: "提示词模板", icon: <FileTextOutlined aria-hidden /> },
          { id: "configuration", label: "检索与模型配置", icon: <SafetyCertificateOutlined aria-hidden /> },
          { id: "usage", label: "模型调用与用量", icon: <SafetyCertificateOutlined aria-hidden /> },
          { id: "connectors", label: "数据源连接器", icon: <FolderOpenOutlined aria-hidden /> },
          { id: "webhooks", label: "事件回调", icon: <BellOutlined aria-hidden /> },
        ]
      : []),
  ];
  const heading = page === "audit" ? "操作审计" : navigation.find((x) => x.id === page)?.label ?? "工作台";
  const readerLibrary = libraries.isError ? undefined : libraries.data?.find(l => l.id === reader?.libraryId);
  const toolbarActions = <Space size={6}><ThemeSwitcher /><NotificationCenter openConnectors={() => navigate("connectors")} enabled={inWorkspace} read={read} openAccessRequests={openAccessRequests} />
            <Dropdown destroyOnHidden trigger={["click"]} menu={{ items: [
              { key: "identity", label: user.displayName + " · " + (user.systemRole === "ADMIN" ? "系统管理员" : "企业成员"), disabled: true },
              ...(managementEntry ? [{ key: "employee-workspace", label: "返回员工工作台", icon: <HomeOutlined aria-hidden /> }] : []),
              { key: "security", label: "账号安全", icon: <SafetyCertificateOutlined /> },
              { type: "divider" },
              { key: "logout", label: "退出登录", icon: <LogoutOutlined /> }
            ], onClick: ({ key }) => {
              if (key === "employee-workspace") void navigate("home", () => location.assign("/workspace"));
              else if (key === "security") setSecurityOpen(true);
              else if (key === "logout") logout();
            } }}>
              <Button className="account-menu-trigger" type="text" aria-label="账号菜单"><Avatar size="small">{user.displayName.slice(0, 1)}</Avatar><span>{user.displayName}</span></Button>
            </Dropdown>
  </Space>;

  return (
    <div className={reader ? "app-shell app-shell-reading" : "app-shell"}>
      {createPortal(toolbarActions, toolbarHost)}
      <aside className="sidebar">
        <div className="brand">
          <span className="brand-symbol">
            <BookOutlined aria-hidden />
          </span>
          知序
        </div>
        <div className="workspace-badge">
          <span className="workspace-dot" />
          企业知识空间
        </div>
        <nav aria-label="主导航">
          {navigation.filter(item => ["home", "libraries", "search", "chat", "notes", "tasks", "reviews", "governance"].includes(item.id)).map(item => (
            <button key={item.id} className={page === item.id ? "nav-item active" : "nav-item"} onClick={() => navigate(item.id)}>{item.icon}<span>{item.label}</span></button>
          ))}
          <details className="nav-secondary" open={! ["home", "libraries", "search", "chat", "notes", "tasks", "reviews", "governance"].includes(page) || undefined}>
            <summary>管理与更多</summary>
            {navigation.filter(item => !["home", "libraries", "search", "chat", "notes", "tasks", "reviews", "governance"].includes(item.id)).map(item => (
              <button key={item.id} className={page === item.id ? "nav-item active" : "nav-item"} onClick={() => navigate(item.id)}>{item.icon}<span>{item.label}</span></button>
            ))}
          </details>
          <Dropdown destroyOnHidden trigger={["click"]} menu={{ items: navigation.filter(item => !["home", "libraries", "search", "chat", "notes", "tasks", "reviews", "governance"].includes(item.id)).map(item => ({ key: item.id, label: item.label, icon: item.icon })), onClick: ({ key }) => navigate(key) }}>
            <Button className="mobile-management" type="text" aria-label="管理与更多">更多</Button>
          </Dropdown>
        </nav>
      </aside>
      <main className="main">
        <header className="topbar">
          <span>
            企业知识空间 <span className="muted"> / {heading}</span>
          </span>
          <Space>
            <div ref={workspaceToolbar} className="workspace-actions-slot" />
          </Space>
        </header>
        <div className="page-content">
          <div className="page-heading">
            <div>
              <h1>
                {page === "home"
                  ? "工作台"
                  : selected && page === "libraries"
                    ? selected.name
                    : heading}
              </h1>
              <p>
                {page === "home"
                  ? "关注待办，快速进入团队资料。"
                  : page === "libraries"
                    ? (selected?.description ??
                      "按团队和主题整理资料，让每一份知识各归其位。")
                    : page === "search"
                      ? "在你有权限访问的资料中查找内容。"
                      : page === "conversationManagement"
                        ? "管理本人会话的名称、归档与导出；日常提问请进入知识问答。"
                      : page === "notes"
                        ? "记录思考，沉淀个人经验。"
                        : page === "tasks"
                          ? "查看资料处理进度，管理失败和待处理任务。"
                          : page === "governance"
                            ? "关注资料到期，及时检查制度与团队知识。"
                            : page === "quality"
                              ? "维护标准问答评测集，提交或处理需要补充的知识。"
                            : page === "statistics"
                              ? "查看有权知识库的资产盘点与检索问答汇总。"
                            : page === "accessRequests"
                              ? "申请所需访问权限，查看审批进度与限时授权。"
                            : page === "userGroups"
                              ? "按成员或动态规则组织账号，为知识库统一授权。"
                            : page === "commentMentions"
                              ? "查看发给你的资料讨论通知。"
                              : "以最小权限管理企业知识空间。"}
              </p>
            </div>
            {(page === "libraries" || page === "home") && (
              <Button
                type="primary"
                icon={<PlusOutlined aria-hidden />}
                onClick={() => setCreateOpen(true)}
              >
                新建知识库
              </Button>
            )}
          </div>

          {libraries.isError && (
            <Alert
              showIcon
              type="error"
              message={(libraries.error as Error).message}
              action={<Button onClick={() => libraries.refetch()}>重试</Button>}
            />
          )}
          {page === "home" && inWorkspace && <WorkspaceDashboard libraries={libraries.isError ? [] : libraries.data ?? []} navigate={navigate} openAccessRequests={openAccessRequests} read={(id, revision) => void read(id, undefined, undefined, undefined, revision)} openLibrary={id => { void navigate("libraries", () => setLibraryId(id)); }} />}
          {page === "libraryManagement" && <LibraryManagement admin={user.systemRole === "ADMIN"} />}
          {page === "libraries" && (
            <>
              {selected ? (
                <>
                  <div className="toolbar">
                    <Button onClick={() => setLibraryId(undefined)}>
                      返回全部知识库
                    </Button>
                    <Space wrap>
                      {selected.libraryType === "DEPARTMENT" && selected.departmentName && <Tag>部门库 · {selected.departmentName}</Tag>}
                      {selected.libraryType === "ENTERPRISE" && <Tag>企业共享库 · {selected.visibility === "ENTERPRISE_MEMBERS" ? "全企业员工" : "授权成员"}</Tag>}
                      <Tag>{hasPermission(selected, "MANAGE") ? "可管理" : hasPermission(selected, "EDIT") ? "可编辑" : "可阅读"}</Tag>
                      {hasPermission(selected, "REVIEW") && <Tag>可审核</Tag>}
                      {selected.state === "ARCHIVED" && (
                        <Tag color="gold">已归档，只读</Tag>
                      )}
                      {hasPermission(selected, "MANAGE") && (
                        <LibraryActions
                          library={selected}
                          onRemoved={() => setLibraryId(undefined)}
                        />
                      )}
                      {hasPermission(selected, "MANAGE") && (
                        <Button
                          icon={<TeamOutlined aria-hidden />}
                          onClick={() => {
                            setMembersOpen(true);
                          }}
                        >
                          管理成员
                        </Button>
                      )}
                      {hasPermission(selected, "MANAGE") && (
                        <DepartmentSharing key={selected.id} library={selected} />
                      )}
                      {hasPermission(selected, "EDIT") &&
                        selected.state === "ACTIVE" && (
                          <LibraryClassification libraryId={selected.id} />
                        )}
                    </Space>
                  </div>
                  <p className="muted quota-caption">
                    已用 {(selected.usedBytes / 1048576).toFixed(2)} /{" "}
                    {(selected.quotaBytes / 1048576).toFixed(2)} MiB
                    {!!selected.reservedBytes &&
                      ` · 上传预留 ${(selected.reservedBytes / 1048576).toFixed(2)} MiB`}
                  </p>
                  {hasPermission(selected, "EDIT") && (
                    <UploadPanel
                      key={selected.id}
                      libraryId={selected.id}
                      writable={selected.state === "ACTIVE"}
                      read={id => void read(id)}
                    />
                  )}
                  <Space wrap className="classification-filters">
                    <Select
                      aria-label="筛选目录"
                      allowClear
                      placeholder="全部目录"
                      value={folderFilter}
                      onChange={setFolderFilter}
                      style={{ minWidth: 220 }}
                      options={[
                        { value: 0, label: "根目录" },
                        ...folderOptions(folders.data ?? []),
                      ]}
                    />
                    <Select
                      aria-label="筛选标签"
                      allowClear
                      placeholder="全部标签"
                      value={tagFilter}
                      onChange={setTagFilter}
                      style={{ minWidth: 180 }}
                      options={(tags.data ?? []).map((tag) => ({
                        value: tag.id,
                        label: tag.name,
                      }))}
                    />
                  </Space>
                  <Alert
                    type="info"
                    showIcon
                    message="支持 TXT、MD、PDF、DOCX、XLSX、PPTX、PNG、JPG。文档处理完成后，可送审并由另一位审核者批准发布。"
                    className="content-alert"
                  />
                  {documents.isError ? (
                    <Alert
                      type="error"
                      message={(documents.error as Error).message}
                    />
                  ) : (
                    <Table
                      rowKey="id"
                      loading={documents.isLoading}
                      dataSource={documents.data}
                      columns={columns}
                      locale={{
                        emptyText: <Empty description="还没有可访问的资料" />,
                      }}
                      pagination={{ pageSize: 10 }}
                      scroll={{ x: 550 }}
                    />
                  )}
                </>
              ) : (
                <LibraryGrid
                  data={libraries.isError ? [] : libraries.data ?? []}
                  loading={libraries.isLoading}
                  open={setLibraryId}
                  create={() => setCreateOpen(true)}
                />
              )}
            </>
          )}
          {page === "conversationManagement" && <Conversations managementOnly libraries={libraries.isError ? [] : libraries.data ?? []} read={read} onDirtyChange={setChatDirty} />}
          {page === "search" && (
            <Search libraries={libraries.isError ? [] : libraries.data ?? []} read={(id, match) => void read(id, undefined, undefined, match)} />
          )}
          {page === "accessRequests" && <AccessRequests key={accessTarget.generation} userId={user.id} onDirtyChange={setAccessDirty} initialView={accessTarget.view} initialLibraryId={accessTarget.libraryId} initialRequestId={accessTarget.requestId} />}
          {page === "userGroups" && user.systemRole === "ADMIN" && <UserGroups onDirtyChange={setGroupsDirty} />}
          {page === "statistics" && <Statistics />}
          {page === "quality" && <KnowledgeQuality libraries={libraries.isError ? [] : libraries.data ?? []} admin={user.systemRole === "ADMIN"} onDirtyChange={setQualityDirty} />}
          {page === "notes" && <Notes onDirtyChange={setNotesDirty} read={read} />}
          {page === "tasks" && <Tasks read={read} admin={user.systemRole === "ADMIN"} />}
          {page === "governance" && <GovernanceTasks read={read} onDirtyChange={setGovernanceDirty} />}
          {page === "reviews" && <ReviewCenter key={reviewView} initialView={reviewView} read={(id, revision) => void read(id, undefined, undefined, undefined, revision)} />}
          {page === "commentMentions" && <CommentMentions read={read} />}
          {page === "users" && <Users currentUserId={user.id} />}
          {page === "organization" && <Organization />}
          {page === "recycle" && <RecycleBin />}
          {page === "audit" && <Audit admin={user.systemRole === "ADMIN"} />}
          {page === "prompts" && user.systemRole === "ADMIN" && <PromptTemplates onDirtyChange={setPromptsDirty} />}
          {page === "configuration" && user.systemRole === "ADMIN" && <ModelConfiguration onDirtyChange={setConfigurationDirty} />}
          {page === "usage" && user.systemRole === "ADMIN" && <ModelUsage />}
          {page === "connectors" && user.systemRole === "ADMIN" && <Connectors libraries={libraries.isError ? [] : libraries.data ?? []} />}
          {page === "webhooks" && user.systemRole === "ADMIN" && <Webhooks libraries={libraries.isError ? [] : libraries.data ?? []} />}
          {page === "apiCredentials" && <ApiCredentials libraries={libraries.isError ? [] : libraries.data ?? []} onDirtyChange={setCredentialsDirty} />}
        </div>
      </main>
      <Modal
        title="新建知识库"
        open={createOpen}
        onCancel={() => setCreateOpen(false)}
        onOk={() => form.submit()}
        confirmLoading={busy}
        okText="创建知识库"
        destroyOnHidden
      >
        <Form
          form={form}
          layout="vertical"
          initialValues={{ description: "", libraryType: "LEGACY" }}
          onFinish={(values) =>
            run(async () => {
              const { description, departmentId } = values;
              const name = values.name.trim();
              const payload = values.libraryType === "DEPARTMENT"
                ? { name, description, libraryType: "DEPARTMENT", departmentId, visibility: "DEPARTMENT_MEMBERS" }
                : values.libraryType === "ENTERPRISE"
                  ? { name, description, libraryType: "ENTERPRISE", visibility: values.visibility }
                  : { name, description };
              const result = await api<{ id: number }>(
                "/libraries",
                json("POST", payload),
              );
              setLibraryId(result.id);
              setPage("libraries");
              setCreateOpen(false);
              form.resetFields();
            }, "知识库已创建")
          }
        >
          {(departmentCreation || enterpriseScopes.length > 0) && <Form.Item label="库类型" name="libraryType">
            <Select options={[
              { value: "LEGACY", label: "普通知识库" },
              ...(departmentCreation ? [{ value: "DEPARTMENT", label: "部门库" }] : []),
              ...(enterpriseScopes.length > 0 ? [{ value: "ENTERPRISE", label: "企业共享库" }] : []),
            ]} />
          </Form.Item>}
          {creationType === "DEPARTMENT" && <Form.Item label="所属部门" name="departmentId"
            preserve={false} rules={[{ required: true, message: "请选择所属部门" }]}>
            <Select showSearch optionFilterProp="label" placeholder="选择部门"
              loading={departments.isFetching}
              disabled={!departmentCreation || departments.isError}
              options={departments.data?.filter(department => departmentCreation?.departmentIds.includes(department.id))
                .map(department => ({ value: department.id, label: `${department.name}（${department.code}）` }))} />
          </Form.Item>}
          {creationType === "DEPARTMENT" && departments.isError && <Alert type="error" showIcon
            message="暂时无法读取部门"
            action={<Button onClick={() => void departments.refetch()}>重试</Button>} />}
          {creationType === "ENTERPRISE" && <Form.Item label="可见范围" name="visibility" preserve={false}
            rules={[{ required: true, message: "请选择企业共享库的可见范围" }]}>
            <Select options={enterpriseScopes} placeholder="选择可见范围" />
          </Form.Item>}
          <Form.Item
            label="知识库名称"
            name="name"
            required
            rules={[libraryNameRule]}
          >
            <Input placeholder="例如：产品与研发知识库" />
          </Form.Item>
          <Form.Item label="用途说明" name="description">
            <Input.TextArea
              rows={3}
              maxLength={1000}
              placeholder="说明适合放入哪些资料，帮助成员理解用途"
            />
          </Form.Item>
          {(creationType !== "ENTERPRISE" || enterpriseVisibility) && <Alert
            type="info"
            message={creationType === "DEPARTMENT"
              ? "直属部门成员默认可阅读已发布资料。编辑、审核与下载需另行授权。"
              : creationType === "ENTERPRISE" && enterpriseVisibility === "ENTERPRISE_MEMBERS"
                ? "全企业有效账号可阅读已发布且未受资料权限限制的内容。编辑、审核与下载需另行授权。"
                : "创建后仅你可访问，可在成员管理中按权限邀请其他企业成员。"}
            showIcon
          />}
        </Form>
      </Modal>
      {selected && <LibraryPermissions key={selected.id} library={selected} open={membersOpen} onClose={() => setMembersOpen(false)} />}
        {reader && <DocumentReader key={`${reader.id}:${readerSession}`} document={reader} library={readerLibrary} userId={user.id} onClose={requestReaderClose}
          returnToNoteSubmission={readerReturn != null} headerActions={<div ref={readerToolbar} className="workspace-actions-slot" />}
          commentTarget={commentTarget} reviewRevision={readerRevision} searchMatch={readerSearchMatch}
          primaryActions={<>
            {reader.status === "DRAFT" && reader.parseState === "READY" && reader.authorId === user.id && readerLibrary?.state === "ACTIVE" && hasPermission(readerLibrary, "EDIT") && <>
              {!reader.noteSubmission && readerLibrary.publishMode === "DIRECT_PUBLISH" && hasPermission(readerLibrary, "PUBLISH") && <Button type="primary" loading={busy} onClick={() => transition("publish")}>发布资料</Button>}
              <ReviewSubmit id={reader.id} busy={busy} primary={reader.noteSubmission || !(readerLibrary.publishMode === "DIRECT_PUBLISH" && hasPermission(readerLibrary, "PUBLISH"))} submit={reviewerId => transition("submit", undefined, reviewerId)} />
            </>}
            {reader.status === "PENDING" && reader.authorId !== user.id && readerLibrary?.state === "ACTIVE" && hasPermission(readerLibrary, "REVIEW") && <>
              <ReviewDecision id={reader.id} busy={busy} decide={transition} />
            </>}
          </>}
          reviewTools={readerLibrary && (reader.authorId === user.id || hasPermission(readerLibrary,"REVIEW") || hasPermission(readerLibrary,"MANAGE"))
            ? <ReviewProcess id={reader.id} onChanged={async () => { await cache.invalidateQueries(); }} /> : undefined}
          reviewStatus={reader.authorId === user.id && ["DRAFT", "PENDING"].includes(reader.status) && reader.parseState === "READY" ? <ReviewGuidance id={reader.id} pending={reader.status === "PENDING"} /> : undefined}
          onOpenOrigin={id => void read(id, undefined, undefined, undefined, 0, { id: reader.id, revision: readerRevision })}
          onCloseComment={() => setCommentTarget(undefined)}
          onChanged={async () => { try { applyReaderRefresh(await api<Document>(`/documents/${reader.id}`)); } catch { closeOpenReader(reader.id); } await cache.invalidateQueries(); }}
          onDeleted={() => { closeOpenReader(reader.id); void cache.invalidateQueries(); }} />}
      <AccountSecurity
        open={securityOpen}
        required={!!user.mustChangePassword}
        onClose={() => setSecurityOpen(false)}
      />
    </div>
  );
}
