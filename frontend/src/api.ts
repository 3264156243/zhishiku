import { clearNoteDrafts } from "./employee/noteDrafts";

export class ApiError extends Error {
  constructor(
    public status: number,
    message: string,
    public code?: string,
  ) {
    super(message);
  }
}
let csrf: { token: string; headerName: string } | undefined;
let sessionEpoch = 0;
const generationConnections = new Set<AbortController>();
export function resetApiSession() { sessionEpoch += 1; csrf = undefined; clearNoteDrafts(); for (const connection of generationConnections) connection.abort(); }
export function isSessionChanged(error: unknown) { return error instanceof DOMException && error.name === "AbortError"; }
function requireSessionEpoch(expected: number) {
  if (expected !== sessionEpoch) throw new DOMException("身份已变化，旧操作已取消", "AbortError");
}
export async function refreshCsrf() {
  const epoch = sessionEpoch;
  let response = await fetch("/api/auth/csrf", {
    credentials: "same-origin",
    cache: "no-store",
  });
  requireSessionEpoch(epoch);
  if (response.status === 401)
    response = await fetch("/api/auth/csrf", {
      credentials: "same-origin",
      cache: "no-store",
    });
  requireSessionEpoch(epoch);
  if (!response.ok)
    throw new ApiError(response.status, "无法获取安全令牌，请检查后台是否启动");
  const next = await response.json();
  requireSessionEpoch(epoch);
  csrf = next;
}
export async function api<T>(
  path: string,
  options: RequestInit = {},
): Promise<T> {
  const epoch = sessionEpoch;
  const method = options.method ?? "GET";
  const headers = new Headers(options.headers);
  if (!["GET", "HEAD"].includes(method)) {
    if (!csrf) await refreshCsrf();
    requireSessionEpoch(epoch);
    headers.set(csrf!.headerName, csrf!.token);
  }
  const response = await fetch(`/api${path}`, {
    ...options,
    headers,
    credentials: "same-origin",
    cache: "no-store",
  });
  requireSessionEpoch(epoch);
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    requireSessionEpoch(epoch);
    if (response.status === 401 && !path.startsWith("/auth/"))
      window.dispatchEvent(new Event("session-expired"));
    throw new ApiError(
      response.status,
      body.message ?? "操作未完成，请稍后重试",
      typeof body.code === "string" ? body.code : undefined,
    );
  }
  if (response.status === 204 || response.headers.get("content-length") === "0") return undefined as T;
  const text = await response.text();
  requireSessionEpoch(epoch);
  return text ? JSON.parse(text) : undefined as T;
}
export function json(method: string, data: unknown): RequestInit {
  return {
    method,
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  };
}

export type GenerationEvent = { kind: "progress"; phase: string } | { kind: "answer"; text: string };
/** POST SSE uses the same session epoch and CSRF boundary as ordinary requests. Never auto-replays. */
export async function streamGeneration(path: string, payload: { requestId: string; [key: string]: unknown },
  onEvent: (event: GenerationEvent) => void, connection: AbortController): Promise<void> {
  const epoch = sessionEpoch;
  generationConnections.add(connection);
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  try {
    if (!csrf) await refreshCsrf();
    requireSessionEpoch(epoch);
    const response = await fetch(`/api${path}`, { method: "POST", credentials: "same-origin", cache: "no-store",
      headers: { "Content-Type": "application/json", Accept: "text/event-stream, application/json", [csrf!.headerName]: csrf!.token },
      body: JSON.stringify(payload), signal: connection.signal });
    requireSessionEpoch(epoch);
    if (!response.ok) {
      const error = await response.json().catch(() => ({})); requireSessionEpoch(epoch);
      if (response.status === 401) window.dispatchEvent(new Event("session-expired"));
      throw new ApiError(response.status, error.message ?? "生成请求未完成");
    }
    if (!response.headers.get("Content-Type")?.startsWith("text/event-stream") || !response.body) throw new Error("生成响应格式异常");
    reader = response.body.getReader();
    const decoder = new TextDecoder("utf-8", { fatal: true });
    let buffer = "", total = 0, done = false, answerSize = 0;
    while (!done) {
      const block = await reader.read(); requireSessionEpoch(epoch);
      if (block.done) break;
      total += block.value.byteLength;
      if (total > 1024 * 1024) throw new Error("生成响应超出限制");
      buffer += decoder.decode(block.value, { stream: true });
      let end: number;
      while ((end = buffer.indexOf("\n\n")) >= 0) {
        const frame = buffer.slice(0, end); buffer = buffer.slice(end + 2);
        if (frame.length > 65536) throw new Error("生成事件超出限制");
        const lines = frame.split("\n"), kind = lines.find(line => line.startsWith("event: "))?.slice(7);
        const text = lines.filter(line => line.startsWith("data: ")).map(line => line.slice(6)).join("\n");
        if (!kind || !text) throw new Error("生成事件格式异常");
        const data = JSON.parse(text); requireSessionEpoch(epoch);
        if (kind === "error") {
          if (!Number.isInteger(data.status) || typeof data.message !== "string") throw new Error("生成错误格式异常");
          if (data.status === 401) window.dispatchEvent(new Event("session-expired"));
          throw new ApiError(data.status, data.message);
        }
        if (kind === "progress") {
          if (!["PREPARING", "GENERATING", "VALIDATING"].includes(data.phase)) throw new Error("生成阶段异常");
          onEvent({ kind, phase: data.phase });
        } else if (kind === "answer") {
          if (typeof data.text !== "string" || !Number.isSafeInteger(data.turnId)) throw new Error("回答事件格式异常");
          answerSize += data.text.length;
          if (answerSize > 24000) throw new Error("回答超出限制");
          onEvent({ kind, text: data.text });
        } else if (kind === "done") {
          if (data.requestId !== payload.requestId || !Number.isSafeInteger(data.turnId)) throw new Error("完成事件不匹配");
          done = true; break;
        } else throw new Error("未知生成事件");
      }
      if (buffer.length > 65536) throw new Error("生成事件超出限制");
    }
    if (!done) throw new Error("生成连接已断开，结果可能已保存，请查看记录后重试");
  } finally {
    await reader?.cancel().catch(() => {}); generationConnections.delete(connection);
  }
}
export interface User {
  id: number;
  username: string;
  displayName: string;
  systemRole: "ADMIN" | "USER";
  enabled: boolean;
  departmentId?: number | null;
  departmentName?: string | null;
  profileVersion?: number;
  mustChangePassword?: boolean;
  auditReader?: boolean;
}
export interface Library {
  id: number;
  name: string;
  description: string;
  ownerId: number;
  version: number;
  memberRole: string;
  state: "ACTIVE" | "ARCHIVED";
  quotaBytes: number;
  usedBytes: number;
  reservedBytes?: number;
  documentLimit?: number;
  canDownload: boolean;
  permissions?: string[];
  publishMode?: "INDEPENDENT_REVIEW" | "DIRECT_PUBLISH";
  libraryType?: "LEGACY" | "PERSONAL" | "DEPARTMENT" | "ENTERPRISE";
  departmentId?: number | null;
  departmentName?: string | null;
  visibility?: "EXPLICIT_MEMBERS" | "OWNER_ONLY" | "DEPARTMENT_MEMBERS" | "ENTERPRISE_MEMBERS";
}
export interface LibraryCreationOptions {
  types: { libraryType: string; visibilities: string[]; departmentIds: number[] }[];
}
export interface Document {
  originalRestricted?: boolean;
  id: number;
  libraryId: number;
  authorId: number;
  title: string;
  filename: string;
  status: string;
  version: number;
  byteSize: number;
  content?: string;
  restricted?: boolean;
  contentRevision?: number;
  noteSubmission?: boolean;
  parseState?: string;
  mediaType?: string;
  locationsJson?: string;
  warningsJson?: string;
}
export interface CitationLocation {
  contentRevision: number;
  kind: "SEGMENT" | "BODY";
  segmentIndex: number | null;
  label: string;
  page: number | null;
  sheet: string | null;
  cell: string | null;
  start: number;
  end: number;
}
export interface Note {
  masked?: boolean;
  archiveRestricted?: boolean;
  restricted?: boolean;
  origin?: "MANUAL" | "CONVERSATION";
  id: number;
  title: string;
  content: string;
  version: number;
  updatedAt?: string;
}
export interface Member {
  userId: number;
  username: string;
  displayName: string;
  memberRole: string;
  enabled: boolean;
  canDownload: boolean;
  permissions?: string[];
}
export interface Department {
  id: number;
  code: string;
  name: string;
  parentId: number | null;
  version: number;
  memberCount: number;
}
export interface NoteRevision {
  version: number;
  title: string;
  createdAt: string;
}
export async function originalDocumentBlob(
  id: number,
  revision?: number,
): Promise<Blob> {
  if (!csrf) await refreshCsrf();
  const path =
    revision === undefined
      ? `/api/documents/${id}/download`
      : `/api/documents/${id}/versions/${revision}/download`;
  const response = await fetch(path, {
    method: "POST",
    headers: { [csrf!.headerName]: csrf!.token },
    credentials: "same-origin",
  });
  if (!response.ok) {
    const body = await response.json().catch(() => ({}));
    if (response.status === 401)
      window.dispatchEvent(new Event("session-expired"));
    throw new ApiError(response.status, body.message ?? "下载失败");
  }
  return response.blob();
}
export async function downloadDocument(
  id: number,
  filename: string,
  revision?: number,
) {
  const url = URL.createObjectURL(await originalDocumentBlob(id, revision));
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = filename;
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
