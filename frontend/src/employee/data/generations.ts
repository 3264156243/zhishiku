import { useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { aborted, client, problem } from './api'
import { ApiError } from './protocol'
import type { Completion } from './protocol'
import type { ConversationDetail, GenerationRecord, SendRequest } from './types'

export const detailKey = (id: number) => ['conversation', id] as const
export const generationsKey = (id: number) => ['generations', id] as const
export const activeGeneration = (record: GenerationRecord) =>
  ['PREPARING', 'GENERATING', 'CANCEL_REQUESTED'].includes(record.state)

const endedWithoutTurn = ['FAILED', 'REJECTED', 'TIMED_OUT', 'CANCELLED']

export interface Attempt {
  request: SendRequest
  phase: 'PREPARING' | 'GENERATING' | 'VALIDATING' | 'CHECKING' | 'UNRESOLVED'
  text?: string
  turnId?: number
  message?: string
  retry?: boolean
}

export function useGenerations() {
  const cache = useQueryClient()
  const [attempts, setAttempts] = useState<Record<number, Attempt>>({})
  const running = useRef(new Set<number>())
  const unresolved = useRef(new Map<number, Attempt>())

  function update(id: number, value?: Attempt) {
    if (value) unresolved.current.set(id, value)
    else unresolved.current.delete(id)
    setAttempts(previous => {
      const next = { ...previous }
      if (value) next[id] = value
      else delete next[id]
      return next
    })
  }

  async function verify(id: number) {
    const [detail, records] = await Promise.allSettled([client.getConversation(id), client.generations(id)])
    for (const result of [detail, records]) {
      if (result.status === 'rejected' && (aborted(result.reason) ||
        result.reason instanceof ApiError && result.reason.status === 401)) throw result.reason
    }
    await Promise.all([
      cache.cancelQueries({ queryKey: detailKey(id), exact: true }),
      cache.cancelQueries({ queryKey: generationsKey(id), exact: true }),
    ])
    if (detail.status === 'fulfilled') cache.setQueryData(detailKey(id), detail.value)
    else void cache.invalidateQueries({ queryKey: detailKey(id) })
    if (records.status === 'fulfilled') cache.setQueryData(generationsKey(id), records.value)
    else void cache.invalidateQueries({ queryKey: generationsKey(id) })
    void cache.invalidateQueries({ queryKey: ['conversations'] })
    return {
      detail: detail.status === 'fulfilled' ? detail.value : undefined,
      records: records.status === 'fulfilled' ? records.value : undefined,
      error: detail.status === 'rejected' ? detail.reason : records.status === 'rejected' ? records.reason : undefined,
    }
  }

  async function reconcile(id: number, attempt: Attempt, cause?: unknown, retry = false, completion?: Completion) {
    update(id, { ...attempt, phase: 'CHECKING', text: undefined })
    const { detail, records, error } = await verify(id)
    const record = records?.find(item => item.requestKey === attempt.request.requestId)
    const turnId = completion?.turnId ?? attempt.turnId ?? record?.turnId
    if (turnId != null && detail?.turns.some(item => item.id === turnId)) {
      update(id)
      return
    }

    const terminal = !!record && endedWithoutTurn.includes(record.state) && record.turnId == null
    const busy = records?.some(activeGeneration)
    const writable = detail?.conversation.state === 'ACTIVE' && !detail.conversation.apiManaged && detail.turns.length < 50
    const canRetry = !!(writable && records && !busy && turnId == null && (!record || terminal))
    if (retry && canRetry && detail) {
      await perform(id, {
        ...attempt.request,
        version: detail.conversation.version,
        requestId: terminal ? crypto.randomUUID() : attempt.request.requestId,
      })
      return
    }

    let message = cause ? problem(cause) : '尚未确认本次生成结果。'
    if (error) message += ` 核对失败。 ${problem(error)}`
    else if (record?.state === 'CANCELLED') message = '服务端已停止本次生成。'
    else if (record && terminal && !cause) message = '服务端确认本次未保存回答。'
    else if (busy) message += ' 服务端仍有生成任务，可查看状态或停止生成。'
    else if (writable === false) message += ' 当前会话为只读。'

    update(id, { ...attempt, phase: 'UNRESOLVED', text: undefined, turnId: turnId ?? undefined, message, retry: canRetry })
  }

  async function perform(id: number, request: SendRequest) {
    let attempt: Attempt = { request, phase: 'PREPARING' }
    update(id, attempt)
    let completion: Completion | undefined
    let cause: unknown
    try {
      completion = await client.generate(id, request, event => {
        attempt = event.kind === 'progress'
          ? { ...attempt, phase: event.phase }
          : { ...attempt, text: (attempt.text ?? '') + event.text, turnId: event.turnId }
        update(id, attempt)
      })
    } catch (error) {
      if (aborted(error) || error instanceof ApiError && error.status === 401) throw error
      cause = error
    }
    await reconcile(id, attempt, cause, false, completion)
  }

  async function run(id: number, action: () => Promise<void>) {
    if (running.current.has(id)) return
    running.current.add(id)
    try {
      await action()
    } catch (error) {
      if (!aborted(error) && !(error instanceof ApiError && error.status === 401)) {
        const current = unresolved.current.get(id)
        if (current) update(id, { ...current, phase: 'UNRESOLVED', message: problem(error), retry: false })
      }
    } finally {
      running.current.delete(id)
    }
  }

  function clearIfSaved(id: number, detail: ConversationDetail, records: GenerationRecord[]) {
    const attempt = unresolved.current.get(id)
    if (!attempt || attempt.phase !== 'UNRESOLVED') return
    const record = records.find(item => item.requestKey === attempt.request.requestId)
    const turnId = attempt.turnId ?? record?.turnId
    if (turnId != null && detail.turns.some(turn => turn.id === turnId)) update(id)
  }

  return {
    attempts,
    send: (id: number, request: SendRequest) => run(id, () => perform(id, request)),
    recheck(id: number, retry = false) {
      const attempt = unresolved.current.get(id)
      if (attempt) return run(id, () => reconcile(id, attempt, undefined, retry))
    },
    clearIfSaved,
    discard(id: number) {
      if (!running.current.has(id)) update(id)
    },
  }
}

