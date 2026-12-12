import { noticeCursor, noticeSignal } from '../../noticeFilters'
import { previewPath } from '../../reading/OriginalPreview'
import type { Preview } from '../../reading/OriginalPreview'
import { ApiError, readGeneration, retrievalBody, scopeParams, searchParams } from './protocol'
import type { GenerationEvent } from './protocol'
import type {
  NoteAttachments, NoteExportFormat, NoteGroup, NoteGroupKind, NoteOrganization, NoteSearch,
  NoteWritingGenerateRequest, NoteWritingPreview, NoteWritingReference, NoteWritingReferenceKey, NoteWritingRequest,
} from './types'
import type {
  AccessApplication, AccessTarget, Citation, Conversation, ConversationDetail, DocumentSummary, GenerationRecord, Library,
  CatalogFilter, CursorPage, Favorite, Folder, Note, NoteOrigin, NoteRevision, NoteSubmission, NoteSubmissionTarget, PersonalRequest, PersonalReview, SearchCapabilities,
  ProcessingTask, ReviewGuidance, SearchHistory, SearchInput, SearchPage, SearchSuggestion, SendRequest, SourceDocument, Tag,
  UploadIdentity, UploadSession, User, WorkspaceSignals,
} from './types'

interface Csrf { token: string; headerName: string }
interface Session { controller: AbortController; csrf?: Promise<Csrf> }

let session: Session = { controller: new AbortController() }
export const sessionExpiredEvent = 'zhixu-workspace-session-expired'

export function resetApiSession() {
  session.controller.abort()
  session = { controller: new AbortController() }
}

function expire(current: Session) {
  if (session !== current) return
  resetApiSession()
  window.dispatchEvent(new Event(sessionExpiredEvent))
}

export function aborted(error: unknown) {
  return error instanceof DOMException && error.name === 'AbortError'
}

export function denied(error: unknown) {
  return error instanceof ApiError && (error.status === 403 || error.status === 404)
}

export function problem(error: unknown) {
  if (error instanceof ApiError) {
    const prefix = ({
      401: '登录已失效',
      403: '当前账号无权执行此操作',
      404: '会话或资料当前不可用',
      409: '服务器内容或版本已变化',
      429: '已有生成或请求过于频繁',
    } as Record<number, string>)[error.status]
    if (!error.status) return error.message
    return [prefix, error.message].filter((part, index, items) => part && items.indexOf(part) === index).join('。') + `（HTTP ${error.status}）`
  }
  return error instanceof Error ? error.message : '请求未完成，请重试。'
}

function json(method: string, value: unknown): RequestInit {
  return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(value) }
}

function awaitWithSignal<T>(pending: Promise<T>, signal: AbortSignal): Promise<T> {
  signal.throwIfAborted()
  return new Promise<T>((resolve, reject) => {
    const abort = () => reject(signal.reason)
    signal.addEventListener('abort', abort, { once: true })
    pending.then(value => {
      signal.removeEventListener('abort', abort)
      if (signal.aborted) reject(signal.reason)
      else resolve(value)
    }, error => {
      signal.removeEventListener('abort', abort)
      reject(error)
    })
  })
}

async function request(current: Session, path: string, options: RequestInit = {}, login = false) {
  const sessionSignal = current.controller.signal
  const signal = options.signal ? AbortSignal.any([sessionSignal, options.signal]) : sessionSignal
  signal.throwIfAborted()
  const headers = new Headers(options.headers)
  if (options.method && !['GET', 'HEAD'].includes(options.method)) {
    // A caller may stop waiting without cancelling the token shared by other requests.
    const csrf = await awaitWithSignal(securityToken(current), signal)
    headers.set(csrf.headerName, csrf.token)
  }
  signal.throwIfAborted()
  let response: Response
  try {
    response = await fetch(`/api${path}`, { ...options, headers, signal, credentials: 'same-origin', cache: 'no-store', redirect: 'error' })
  } catch {
    signal.throwIfAborted()
    throw new ApiError(0, '无法连接后端，请检查网络或代理配置后重试。')
  }
  signal.throwIfAborted()
  if (!response.ok) {
    const payload = await response.json().catch(() => null)
    signal.throwIfAborted()
    if (response.status === 401 && !login) expire(current)
    if (response.status === 403) current.csrf = undefined
    throw new ApiError(response.status, typeof payload?.message === 'string' ? payload.message : response.statusText || '服务器请求失败',
      typeof payload?.code === 'string' ? payload.code : undefined)
  }
  return { response, signal }
}

function securityToken(current: Session) {
  if (!current.csrf) {
    current.csrf = request(current, '/auth/csrf', { signal: AbortSignal.timeout(8000) }).then(async ({ response, signal }) => {
      const value: Csrf = await response.json()
      signal.throwIfAborted()
      if (!value || typeof value.token !== 'string' || typeof value.headerName !== 'string' || !value.token || !value.headerName) {
        throw new Error('安全令牌响应格式异常。')
      }
      return value
    }).catch(error => {
      current.csrf = undefined
      throw error
    })
  }
  return current.csrf
}

async function api<T>(path: string, options: RequestInit = {}, login = false): Promise<T> {
  const { response, signal } = await request(session, path, options, login)
  if (response.status === 204) return undefined as T
  const body = await response.text()
  signal.throwIfAborted()
  if (!body) return undefined as T
  if (!response.headers.get('Content-Type')?.includes('json')) {
    throw new ApiError(response.status, '接口未返回 JSON，请检查隔离 API 代理配置。')
  }
  return JSON.parse(body) as T
}

// Shared employee modules must retain the same session cancellation and CSRF boundary.
export { api as workspaceApi }

async function searchRequest<T>(path: string, options: RequestInit, signal: AbortSignal | undefined, milliseconds = 10_000) {
  const deadline = AbortSignal.timeout(milliseconds)
  try {
    return await api<T>(path, { ...options, signal: signal ? AbortSignal.any([signal, deadline]) : deadline })
  } catch (error) {
    if (deadline.aborted && !signal?.aborted) throw new Error('搜索请求超时，请重试。')
    throw error
  }
}

async function readNoteDownload(path: string, fallback: string, expectedType: RegExp, signal: AbortSignal,
  expectedExtension?: string) {
  const result = await request(session, path, { signal, referrerPolicy: 'origin' })
  const disposition = result.response.headers.get('Content-Disposition') ?? ''
  if (!/^attachment\b/i.test(disposition) || !expectedType.test(result.response.headers.get('Content-Type') ?? '')) {
    await result.response.body?.cancel()
    throw new Error('服务器未返回可下载文件，请重试。')
  }
  let filename = fallback
  const encoded = /;\s*filename\*=UTF-8'[^']*'([^;]+)/i.exec(disposition)?.[1]
  if (encoded) {
    try {
      const decoded = decodeURIComponent(encoded.trim())
      if (decoded && decoded === decoded.trim() && !decoded.endsWith('.') &&
          !/[\\/:*?"<>|\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(decoded) &&
          (!expectedExtension || decoded.toLowerCase().endsWith(expectedExtension))) filename = decoded
    } catch { /* Keep the safe filename if the header is malformed. */ }
  }
  const blob = await result.response.blob()
  result.signal.throwIfAborted()
  if (!blob.size) throw new Error('下载文件为空，请重试。')
  return { blob, filename }
}

export const client = {
  me: (signal?: AbortSignal) => api<User>('/auth/me', { signal }),
  async login(username: string, password: string) {
    resetApiSession()
    const current = session
    await api('/auth/login', { method: 'POST', body: new URLSearchParams({ username, password }) }, true)
    current.controller.signal.throwIfAborted()
    current.csrf = undefined
    await securityToken(current)
    return client.me()
  },
  logout: () => api<void>('/auth/logout', { method: 'POST' }),
  changePassword: (currentPassword: string, newPassword: string) =>
    api<void>('/auth/password', json('POST', { currentPassword, newPassword })),
  listLibraries: (signal?: AbortSignal) => api<Library[]>('/libraries', { signal }),
  libraryCreationOptions: (signal?: AbortSignal) => api<unknown>('/libraries/creation-options', { signal }),
  createPersonalLibrary: (name: string, description: string, signal: AbortSignal) => api<{ id: number }>('/libraries', {
    ...json('POST', { name, description, libraryType: 'PERSONAL', visibility: 'OWNER_ONLY' }), signal,
  }),
  listUploads: (id: number, signal?: AbortSignal) => api<UploadSession[]>(`/libraries/${id}/uploads`, { signal }),
  beginUpload: (id: number, identity: UploadIdentity, signal: AbortSignal) =>
    api<UploadSession>(`/libraries/${id}/uploads`, { ...json('POST', identity), signal }),
  getUpload: (id: string, signal: AbortSignal) => api<UploadSession>(`/uploads/${encodeURIComponent(id)}`, { signal }),
  putUploadChunk: (id: string, index: number, chunk: Blob, sha256: string, signal: AbortSignal) =>
    api<void>(`/uploads/${encodeURIComponent(id)}/chunks/${index}`, {
      method: 'PUT', body: chunk, signal, headers: { 'Content-Type': 'application/octet-stream', 'X-Chunk-SHA256': sha256 },
    }),
  completeUpload: (id: string, signal: AbortSignal) =>
    api<{ id: number }>(`/uploads/${encodeURIComponent(id)}/complete`, { method: 'POST', signal }),
  cancelUpload: (id: string, signal: AbortSignal) =>
    api<void>(`/uploads/${encodeURIComponent(id)}`, { method: 'DELETE', signal }),
  listDocuments(id: number, filter: CatalogFilter, signal?: AbortSignal) {
    const params = new URLSearchParams()
    if (filter.folderId != null) params.set('folder', String(filter.folderId))
    if (filter.tagId != null) params.set('tag', String(filter.tagId))
    return api<DocumentSummary[]>(`/libraries/${id}/documents?${params}`, { signal })
  },
  listFolders: (id: number, signal?: AbortSignal) => api<Folder[]>(`/libraries/${id}/folders`, { signal }),
  listTags: (id: number, signal?: AbortSignal) => api<Tag[]>(`/libraries/${id}/tags`, { signal }),
  listNotes: (signal?: AbortSignal) => api<Note[]>('/notes', { signal }),
  searchNotes: ({ q, folderId, tagId }: NoteSearch, signal?: AbortSignal) => {
    const params = new URLSearchParams({ q })
    if (folderId !== undefined) params.set('folderId', String(folderId))
    if (tagId !== undefined) params.set('tagId', String(tagId))
    return api<Note[]>(`/notes/search?${params}`, { signal })
  },
  noteGroups: (signal?: AbortSignal) => api<NoteGroup[]>('/note-groups', { signal }),
  createNoteGroup: (kind: NoteGroupKind, name: string, signal: AbortSignal) =>
    api<NoteGroup>('/note-groups', { ...json('POST', { kind, name }), signal }),
  renameNoteGroup: (id: number, version: number, name: string, signal: AbortSignal) =>
    api<NoteGroup>(`/note-groups/${id}`, { ...json('PUT', { version, name }), signal }),
  deleteNoteGroup: (id: number, version: number, signal: AbortSignal) =>
    api<void>(`/note-groups/${id}?version=${version}`, { method: 'DELETE', signal }),
  noteOrganization: (id: number, signal?: AbortSignal) => api<NoteOrganization>(`/notes/${id}/organization`, { signal }),
  organizeNote: (id: number, value: NoteOrganization, signal: AbortSignal) =>
    api<NoteOrganization>(`/notes/${id}/organization`, { ...json('PUT', value), signal }),
  noteAttachments: (id: number, signal: AbortSignal) =>
    api<NoteAttachments>(`/notes/${id}/attachments`, { signal }),
  addNoteAttachment: (id: number, value: { version: number; documentId: number; revision: number }, signal: AbortSignal) =>
    api<NoteAttachments>(`/notes/${id}/attachments`, { ...json('POST', value), signal }),
  removeNoteAttachment: (id: number, attachmentId: number, version: number, signal: AbortSignal) =>
    api<NoteAttachments>(`/notes/${id}/attachments/${attachmentId}?version=${version}`, { method: 'DELETE', signal }),
  downloadNoteAttachment: (id: number, attachmentId: number, signal: AbortSignal) =>
    readNoteDownload(`/notes/${id}/attachments/${attachmentId}/file`, `附件-${attachmentId}`,
      /^application\/octet-stream\b/i, signal),
  getNote: (id: number, signal?: AbortSignal) => api<Note>(`/notes/${id}`, { signal }),
  noteOrigin: (id: number, signal?: AbortSignal) => api<NoteOrigin | null>(`/notes/${id}/origin`, { signal }),
  saveAnswerNote: (conversation: number, turn: number, version: number, signal: AbortSignal) =>
    api<Note>(`/conversations/${conversation}/turns/${turn}/note`, { ...json('POST', { version }), signal }),
  createNote: () => api<{ id: number }>('/notes', json('POST', { title: '未命名笔记', content: '', version: 0 })),
  saveNote: (id: number, note: Pick<Note, 'title' | 'content' | 'version'>, signal?: AbortSignal) =>
    api<Note>(`/notes/${id}`, { ...json('PUT', note), signal }),
  noteWritingAvailability: (id: number, signal: AbortSignal) =>
    api<{ available: boolean; reason?: string; referencesAllowed?: boolean }>(`/notes/${id}/writing/availability`, { signal }),
  noteWritingReference: (id: number, { documentId, version }: NoteWritingReferenceKey, signal: AbortSignal) =>
    api<NoteWritingReference>(`/notes/${id}/writing/references?documentId=${documentId}&version=${version}`, { signal }),
  preflightNoteWriting: (id: number, value: NoteWritingRequest, signal: AbortSignal) =>
    api<NoteWritingRequest & { characters: number }>(`/notes/${id}/writing/preflight`, { ...json('POST', value), signal }),
  generateNoteWriting: (id: number, value: NoteWritingGenerateRequest, requestId: string, signal: AbortSignal) =>
    api<NoteWritingPreview>(`/notes/${id}/writing/generate`, { ...json('POST', { ...value, requestId }), signal }),
  applyNoteWriting: (id: number, candidateId: string, signal: AbortSignal) =>
    api<{ version: number }>(`/notes/${id}/writing/apply`, { ...json('POST', { candidateId }), signal }),
  noteHistory: (id: number, signal?: AbortSignal) => api<NoteRevision[]>(`/notes/${id}/history`, { signal }),
  noteRevision: (id: number, version: number, signal?: AbortSignal) => api<Note>(`/notes/${id}/history/${version}`, { signal }),
  restoreNote: (id: number, currentVersion: number, targetVersion: number, key: string, signal?: AbortSignal) =>
    api<Note>(`/notes/${id}/restore`, { method: 'POST', signal,
      headers: { 'Content-Type': 'application/json', 'Idempotency-Key': key },
      body: JSON.stringify({ currentVersion, targetVersion }) }),
  noteSubmissions: (id: number, signal?: AbortSignal) => api<NoteSubmission[]>(`/notes/${id}/submissions`, { signal }),
  noteSubmissionTargets: (id: number, version: number, signal: AbortSignal) =>
    api<NoteSubmissionTarget[]>(`/notes/${id}/submission-targets?version=${version}`, { signal }),
  submitNote: (id: number, version: number, libraryId: number, signal: AbortSignal) =>
    api<NoteSubmission>(`/notes/${id}/submissions`, { ...json('POST', { version, libraryId }), signal }),
  listFavorites: (signal?: AbortSignal) => api<Favorite[]>('/search/favorites', { signal }),
  setFavorite: (id: number, selected: boolean) =>
    api<void>(`/search/favorites/${id}`, { method: selected ? 'PUT' : 'DELETE' }),
  searchCapabilities: (signal?: AbortSignal) => api<SearchCapabilities>('/search/capabilities', { signal }),
  searchAuthors: (ids: number[], signal?: AbortSignal) =>
    api<{ id: number; displayName: string }[]>(`/search/authors?${scopeParams(ids)}`, { signal }),
  searchHistory: (signal?: AbortSignal) => api<SearchHistory[]>('/search/history?includeSemantic=true', { signal }),
  searchSuggestions: (q: string, ids: number[], signal?: AbortSignal) =>
    searchRequest<SearchSuggestion[]>(`/search/suggestions?${scopeParams(ids)}&q=${encodeURIComponent(q)}`, {}, signal),
  quickSearch: (q: string, ids: number[], signal?: AbortSignal) =>
    searchRequest<SearchPage>(`/search/quick?${scopeParams(ids)}&q=${encodeURIComponent(q)}&mode=fulltext`, {}, signal),
  rememberSearch: ({ q, mode, libraryIds }: SearchInput) => api<void>('/search/history', json('POST', {
    query: q, mode: mode ?? 'fulltext',
    ...(libraryIds.length === 1 ? { libraryId: libraryIds[0] } : libraryIds.length > 1 ? { libraryIds } : {}),
  })),
  removeSearchHistory: (id?: number) => api<void>('/search/history' + (id == null ? '' : '/' + id), { method: 'DELETE' }),
  workspaceSignals: (signal?: AbortSignal, cursor?: string) => api<WorkspaceSignals>('/workspace/signals' + noticeCursor(cursor), { signal: noticeSignal(signal) }),
  readNotice: (key: string, signal?: AbortSignal, cursor?: string) =>
    api<void>(`/workspace/notifications/${encodeURIComponent(key)}/read` + noticeCursor(cursor), { method: 'POST', signal: noticeSignal(signal) }),
  mentionTarget: (id: number, signal?: AbortSignal) =>
    api<{ documentId: number; commentId: number }>(`/comment-mentions/${id}/target`, { signal }),
  myRequests: (before?: number, signal?: AbortSignal) =>
    api<CursorPage<PersonalRequest>>('/access-requests/mine' + (before ? `?before=${before}` : ''), { signal }),
  resolveAccessRequest: (code: string, signal: AbortSignal) =>
    api<AccessTarget>('/access-requests/resolve', { ...json('POST', { code }), signal }),
  applyForAccess: (application: AccessApplication, signal: AbortSignal) =>
    api<PersonalRequest>('/access-requests', { ...json('POST', application), signal }),
  withdrawAccessRequest: (id: number, version: number, signal: AbortSignal) =>
    api<PersonalRequest>(`/access-requests/${id}/withdraw`, { ...json('POST', { version }), signal }),
  myReviews: (before?: number, signal?: AbortSignal) =>
    api<CursorPage<PersonalReview>>('/reviews?view=mine' + (before ? `&before=${before}` : ''), { signal }),
  getDocument: (id: number, signal?: AbortSignal) => api<SourceDocument>(`/documents/${id}`, { signal }),
  processingTask: (id: number, signal?: AbortSignal) => api<ProcessingTask | null | undefined>(`/documents/${id}/processing-task`, { signal }),
  retryProcessing: (id: number, version: number, signal: AbortSignal) =>
    api<void>(`/tasks/${id}/retry`, { ...json('POST', { version }), signal }),
  reviewGuidance: (id: number, signal?: AbortSignal, revision = 0) =>
    api<ReviewGuidance>(`/documents/${id}/review-guidance${revision ? `?revision=${revision}` : ''}`, { signal }),
  changeDocumentStatus: (id: number, version: number, action: 'submit' | 'publish', signal: AbortSignal) =>
    api<void>(`/documents/${id}/transition`, { ...json('POST', { version, action }), signal }),
  getCitation: (id: number, turn: number, index: number, signal?: AbortSignal) =>
    api<Citation>(`/conversations/${id}/turns/${turn}/citations/${index}`, { signal }),
  preview: (id: number, revision: number, page: number, signal?: AbortSignal) =>
    api<Preview>(previewPath(id, revision, page), { method: 'POST', signal }),
  search: (input: SearchInput, signal?: AbortSignal, limit = 20) => {
    const headers = new Headers()
    if (input.statisticsRequestId) headers.set('X-Statistics-Request-Id', input.statisticsRequestId)
    if (input.mode === 'semantic' || input.mode === 'hybrid') {
      headers.set('Content-Type', 'application/json')
      return searchRequest<SearchPage>('/search/retrieval', {
        method: 'POST', headers, body: JSON.stringify(retrievalBody(input, limit)),
      }, signal, input.rerank ? 20_000 : 10_000)
    }
    return searchRequest<SearchPage>(`/search/fulltext?${searchParams(input, limit)}`, { headers }, signal)
  },
  verifySearch: (libraryIds: number[], versions: Record<string, number>, signal?: AbortSignal) =>
    searchRequest<void>('/search/retrieval/verify', json('POST', { libraryIds, versions, includeInactive: false }), signal, 4_000),
  listConversations: (signal?: AbortSignal) => api<Conversation[]>('/conversations', { signal }),
  getConversation: (id: number, signal?: AbortSignal) => api<ConversationDetail>(`/conversations/${id}`, { signal }),
  updateConversation: (id: number, value: { version: number; title: string; state: string }, signal: AbortSignal) =>
    api<Conversation>(`/conversations/${id}`, { ...json('PUT', value), signal }),
  deleteConversation: (id: number, signal: AbortSignal) => api<void>(`/conversations/${id}`, { method: 'DELETE', signal }),
  async exportConversation(id: number, version: number, signal: AbortSignal) {
    const result = await request(session, `/conversations/${id}/export?version=${version}`, { signal, referrerPolicy: 'origin' })
    if (!/^attachment\b/i.test(result.response.headers.get('Content-Disposition') ?? '') ||
        !/^(application\/octet-stream|text\/markdown)\b/i.test(result.response.headers.get('Content-Type') ?? '')) {
      await result.response.body?.cancel()
      throw new Error('导出响应格式异常，未下载文件。请检查站点代理后重试。')
    }
    const blob = await result.response.blob()
    result.signal.throwIfAborted()
    if (!blob.size) throw new Error('导出文件为空，请核对会话后重试。')
    return blob
  },
  exportNote(id: number, version: number, signal: AbortSignal, format: NoteExportFormat = 'md', attachmentVersion?: number) {
    const params = new URLSearchParams({ version: String(version) })
    if (format === 'zip') params.set('format', format)
    if (attachmentVersion !== undefined) params.set('attachmentVersion', String(attachmentVersion))
    const expectedType = format === 'zip' ? /^(application\/zip|application\/octet-stream)\b/i
      : /^(application\/octet-stream|text\/markdown)\b/i
    return readNoteDownload(`/notes/${id}/export?${params}`, `笔记-${id}.${format}`, expectedType, signal, `.${format}`)
  },
  createConversation: (title: string, libraryIds: number[]) =>
    api<Conversation>('/conversations/scoped', json('POST', { title, libraryIds })),
  generations: (id: number, signal?: AbortSignal) => api<GenerationRecord[]>(`/conversations/${id}/generations`, { signal }),
  cancel: (id: number, requestKey: string) =>
    api<GenerationRecord>(`/conversations/${id}/generations/${encodeURIComponent(requestKey)}/cancel`, { method: 'POST' }),
  async generate(id: number, body: SendRequest, onEvent: (event: GenerationEvent) => void) {
    const current = session
    const { response, signal } = await request(current, `/conversations/${id}/turns/stream`, {
      ...json('POST', body),
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream, application/json' },
    })
    if (!response.headers.get('Content-Type')?.startsWith('text/event-stream') || !response.body) {
      throw new Error('生成响应格式异常。')
    }
    try {
      return await readGeneration(response.body, id, body, onEvent, signal)
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) expire(current)
      throw error
    }
  },
}

