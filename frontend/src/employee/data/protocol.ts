import type { Library, SearchInput, SendRequest } from './types'

export type GenerationEvent =
  | { kind: 'progress'; phase: 'PREPARING' | 'GENERATING' | 'VALIDATING' }
  | { kind: 'answer'; text: string; turnId: number }

export interface Completion {
  conversationId: number
  turnId: number
  requestId: string
}

export class ApiError extends Error {
  constructor(public status: number, message: string, public code?: string) {
    super(message)
    this.name = 'ApiError'
  }
}

export async function readGeneration(
  stream: ReadableStream<Uint8Array>,
  id: number,
  request: SendRequest,
  onEvent: (event: GenerationEvent) => void,
  signal: AbortSignal,
): Promise<Completion> {
  const reader = stream.getReader()
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let buffer = ''
  let bytes = 0
  let answerLength = 0
  let answerTurn: number | undefined
  try {
    while (true) {
      signal.throwIfAborted()
      const chunk = await reader.read()
      signal.throwIfAborted()
      if (chunk.done) break
      bytes += chunk.value.byteLength
      if (bytes > 1024 * 1024) throw new Error('生成响应超出限制。')
      buffer += decoder.decode(chunk.value, { stream: true })
      let boundary: RegExpExecArray | null
      while ((boundary = /\r?\n\r?\n/.exec(buffer))) {
        const frame = buffer.slice(0, boundary.index)
        buffer = buffer.slice(boundary.index + boundary[0].length)
        if (frame.length > 65_536) throw new Error('生成事件超出限制。')
        const lines = frame.split(/\r?\n/)
        const event = lines.find(line => line.startsWith('event:'))?.slice(6).trim()
        const raw = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5).replace(/^ /, '')).join('\n')
        if (!event && !raw) continue
        if (!event || !raw) throw new Error('生成事件格式异常。')
        const data = JSON.parse(raw)
        if (!data || typeof data !== 'object') throw new Error('生成事件格式异常。')
        if (event === 'error') {
          if (!Number.isInteger(data.status) || typeof data.message !== 'string') throw new Error('生成错误格式异常。')
          throw new ApiError(data.status, data.message)
        }
        if (event === 'progress' && ['PREPARING', 'GENERATING', 'VALIDATING'].includes(data.phase)) {
          onEvent({ kind: 'progress', phase: data.phase })
        } else if (event === 'answer' && typeof data.text === 'string' &&
          Number.isSafeInteger(data.turnId) && (answerTurn === undefined || data.turnId === answerTurn)) {
          answerLength += data.text.length
          if (answerLength > 24_000) throw new Error('回答超出限制。')
          answerTurn = data.turnId
          onEvent({ kind: 'answer', text: data.text, turnId: data.turnId })
        } else if (event === 'done' && data.requestId === request.requestId && data.conversationId === id &&
          Number.isSafeInteger(data.turnId) && (answerTurn === undefined || data.turnId === answerTurn)) {
          return { conversationId: id, turnId: data.turnId, requestId: request.requestId }
        } else {
          throw new Error('生成事件与本次请求不匹配。')
        }
      }
      if (buffer.length > 65_536) throw new Error('生成事件超出限制。')
    }
    throw new Error('生成连接已断开，正在确认是否已保存回答。')
  } finally {
    await reader.cancel().catch(() => {})
    reader.releaseLock()
  }
}

export function normalizeQuestion(draft: string) {
  const normalized = draft.replace(/[\r\n\u2028\u2029]+/g, ' ')
  if (/[\u0000-\u001f\u007f-\u009f]/.test(normalized)) throw new Error('问题中含有控制字符，请删除后再发送。')
  const question = normalized.trim()
  if (!question) throw new Error('请输入问题。')
  if (Array.from(question).length > 256) throw new Error('问题最多 256 个字符。')
  return question
}

export function scopeParams(libraryIds: number[]) {
  const params = new URLSearchParams()
  if (libraryIds.length === 1) params.set('libraryId', String(libraryIds[0]))
  else libraryIds.forEach(id => params.append('libraryIds', String(id)))
  return params
}

function dateBoundary(value: string | undefined, inclusiveEnd = false) {
  if (!value) return
  const date = new Date(value + 'T00:00:00')
  if (inclusiveEnd) date.setDate(date.getDate() + 1)
  return Number.isFinite(date.getTime()) ? date.toISOString() : undefined
}

export function searchParams(input: SearchInput, limit = 20) {
  const params = scopeParams(input.libraryIds)
  params.set('q', input.q)
  params.set('page', String(input.page))
  params.set('pageSize', String(limit))
  if (input.mode) params.set('mode', input.mode)
  if (input.libraryIds.length === 1) {
    if (input.folderId != null) params.set('folderId', String(input.folderId))
    if (input.tagId != null) params.set('tagId', String(input.tagId))
  }
  if (input.fileType) params.set('fileType', input.fileType)
  if (input.authorId != null) params.set('authorId', String(input.authorId))
  if (input.sort) params.set('sort', input.sort)
  const from = dateBoundary(input.from)
  const before = dateBoundary(input.until, true)
  if (from) params.set('updatedFrom', from)
  if (before) params.set('updatedBefore', before)
  return params
}

export function retrievalBody(input: SearchInput, limit = 20) {
  const params = searchParams(input, limit)
  return {
    q: input.q, libraryIds: input.libraryIds, page: input.page, pageSize: limit,
    method: input.mode, sort: input.sort ?? 'relevance', includeInactive: false, rerank: input.rerank ?? false,
    folderId: params.has('folderId') ? Number(params.get('folderId')) : null,
    tagId: params.has('tagId') ? Number(params.get('tagId')) : null,
    fileType: input.fileType ?? null, authorId: input.authorId ?? null,
    updatedFrom: params.get('updatedFrom'), updatedBefore: params.get('updatedBefore'),
  }
}

export function canReadLibrary(library: Library) {
  if (Array.isArray(library.permissions)) return library.permissions.includes('READ')
  return ['OWNER', 'READER', 'EDITOR', 'REVIEWER'].includes(library.memberRole ?? '')
}
