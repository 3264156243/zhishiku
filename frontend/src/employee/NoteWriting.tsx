import { useEffect, useId, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Feedback, Modal } from './WorkspaceParts'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note, NoteWritingLanguage, NoteWritingOperation, NoteWritingPreview, NoteWritingRange } from './data/types'
import './NoteWriting.css'

export type SavedNoteSelection = NoteWritingRange & { text: string }

const operations: Record<NoteWritingOperation, string> = {
  SUMMARIZE: '摘要',
  EXPAND: '扩写',
  REPHRASE: '改写',
  TRANSLATE: '翻译',
}
const languages: Record<NoteWritingLanguage, string> = {
  'zh-CN': '简体中文', en: '英语', ja: '日语', ko: '韩语', fr: '法语', de: '德语', es: '西班牙语',
}

function splitsSurrogatePair(text: string, offset: number) {
  const high = text.charCodeAt(offset - 1)
  const low = text.charCodeAt(offset)
  return high >= 0xd800 && high <= 0xdbff && low >= 0xdc00 && low <= 0xdfff
}

export function savedNoteSelection(note: Note, input: HTMLTextAreaElement): SavedNoteSelection {
  const saved = note.content
  if (input.value !== saved.replace(/\r\n?/g, '\n')) throw new Error('请先保存笔记，再重新选择正文。')
  const start = input.selectionStart
  const end = input.selectionEnd
  if (start === end) throw new Error('请先在正文中选择需要处理的文字。')

  // Browsers normalize textarea values to LF. The server uses raw saved UTF-16 offsets.
  let startUtf16 = 0
  let endUtf16 = 0
  for (let position = 0; position < end; position++) {
    if (position === start) startUtf16 = endUtf16
    endUtf16 += saved[endUtf16] === '\r' && saved[endUtf16 + 1] === '\n' ? 2 : 1
  }
  if (splitsSurrogatePair(saved, startUtf16) || splitsSurrogatePair(saved, endUtf16))
    throw new Error('选区包含不完整的字符，请重新选择正文。')
  const selected = saved.slice(startUtf16, endUtf16)
  if (!selected.trim()) throw new Error('请选择包含文字的选区。')
  if ([...selected].length > 4000) throw new Error('请选择 4000 个字符以内的正文。')
  return { version: note.version, startUtf16, endUtf16, text: selected }
}

function deadline(signal: AbortSignal, milliseconds: number) {
  return AbortSignal.any([signal, AbortSignal.timeout(milliseconds)])
}

type ApplyAttempt = { candidateId: string; unchanged: boolean; version?: number }
type WritingPhase = 'generating' | 'applying'

export function NoteWriting({ noteId, selection, current, clean, onClose, onRefresh, onApplied }: {
  noteId: number
  selection: SavedNoteSelection
  current: boolean
  clean: boolean
  onClose: () => void
  onRefresh: () => void
  onApplied: (note: Note, appliedVersion: number) => void
}) {
  const [operation, setOperation] = useState<NoteWritingOperation>('REPHRASE')
  const [language, setLanguage] = useState<NoteWritingLanguage>('en')
  const [phase, setPhase] = useState<WritingPhase>()
  const [preview, setPreview] = useState<NoteWritingPreview>()
  const [attempt, setAttempt] = useState<ApplyAttempt>()
  const [failure, setFailure] = useState('')
  const [stale, setStale] = useState(false)
  const [expired, setExpired] = useState(false)
  const operationId = useId()
  const languageId = useId()
  const active = useRef<{ controller: AbortController; phase: WritingPhase }>(null)
  const availability = useQuery({
    queryKey: ['note-writing-availability', noteId],
    queryFn: ({ signal }) => client.noteWritingAvailability(noteId, deadline(signal, 8_000)),
    refetchOnMount: 'always', refetchInterval: 8_000, retry: false, gcTime: 0,
  })
  const allowed = availability.isFetchedAfterMount && !availability.isError && availability.data?.available === true
  const stillCurrent = current && !stale
  const candidate = allowed && stillCurrent && !expired ? preview : undefined
  const availableMessage = availability.data?.reason || '当前笔记的 AI 写作不可用。'

  useEffect(() => () => active.current?.controller.abort(), [])
  useEffect(() => {
    if (stillCurrent && (allowed || !availability.isFetchedAfterMount)) return
    if (active.current?.phase === 'generating') active.current.controller.abort()
    setPreview(undefined)
  }, [allowed, availability.isFetchedAfterMount, stillCurrent])
  useEffect(() => {
    if (!preview) return
    const timer = window.setTimeout(() => setExpired(true), Math.max(0, Date.parse(preview.expiresAt) - Date.now()))
    return () => window.clearTimeout(timer)
  }, [preview])

  function changeOperation(value: NoteWritingOperation) {
    setOperation(value)
    setPreview(undefined)
    setExpired(false)
    setFailure('')
  }

  function handleError(error: unknown) {
    if (error instanceof ApiError && error.status === 409) {
      setStale(true)
      setPreview(undefined)
      setFailure('笔记或选区已变化。请关闭窗口并重新选择文字。')
      onRefresh()
      return
    }
    if (denied(error)) {
      setPreview(undefined)
      void availability.refetch()
      onRefresh()
    }
    setFailure(error instanceof DOMException && error.name === 'TimeoutError'
      ? '等待结果超时，请重试。' : problem(error))
  }

  async function generate() {
    if (!stillCurrent || !allowed || active.current || attempt) return
    const controller = new AbortController()
    active.current = { controller, phase: 'generating' }
    setPhase('generating')
    setPreview(undefined)
    setExpired(false)
    setFailure('')
    const { version, startUtf16, endUtf16 } = selection
    const command = { version, startUtf16, endUtf16, operation, ...(operation === 'TRANSLATE' ? { targetLanguage: language } : {}) }
    let requested = false
    try {
      const preflight = await client.preflightNoteWriting(noteId, command, deadline(controller.signal, 8_000))
      if (preflight?.version !== version || preflight.startUtf16 !== startUtf16 || preflight.endUtf16 !== endUtf16 ||
          preflight.operation !== operation || (preflight.targetLanguage ?? undefined) !== command.targetLanguage ||
          !Number.isSafeInteger(preflight.characters) || preflight.characters <= 0) {
        throw new Error('无法核对已保存选区，请重新选择文字。')
      }
      requested = true
      const result = await client.generateNoteWriting(noteId, command, crypto.randomUUID(), deadline(controller.signal, 45_000))
      controller.signal.throwIfAborted()
      if (result?.version !== version || result.startUtf16 !== startUtf16 || result.endUtf16 !== endUtf16 ||
          typeof result.candidateId !== 'string' || !result.candidateId ||
          typeof result.result !== 'string' || !result.result.trim() || !Number.isFinite(Date.parse(result.expiresAt))) {
        throw new Error('生成结果无法核对，请重新生成。')
      }
      setPreview(result)
    } catch (error) {
      if (!controller.signal.aborted && !aborted(error)) {
        if (requested && (error instanceof DOMException && error.name === 'TimeoutError' || error instanceof ApiError && error.status === 0))
          setFailure('本次生成结果未返回。重新生成会发起新的模型调用。')
        else handleError(error)
      }
    } finally {
      active.current = null
      setPhase(undefined)
    }
  }

  async function apply(next: ApplyAttempt) {
    if (active.current || next.version == null && (!clean || !allowed)) return
    const controller = new AbortController()
    active.current = { controller, phase: 'applying' }
    setPhase('applying')
    setFailure('')
    let receipt = next.version
    try {
      if (receipt == null) {
        const result = await client.applyNoteWriting(noteId, next.candidateId, deadline(controller.signal, 10_000))
        if (!Number.isSafeInteger(result?.version) || result.version < selection.version ||
          result.version === selection.version && !next.unchanged)
          throw new Error('暂时无法确认替换结果。')
        receipt = result.version
      }
      const saved = await client.getNote(noteId, deadline(controller.signal, 8_000))
      controller.signal.throwIfAborted()
      if (saved?.id !== noteId || !saved.restricted && saved.version < receipt)
        throw new Error('暂时无法读取替换后的版本。')
      onApplied(saved, receipt)
    } catch (error) {
      if (controller.signal.aborted || aborted(error)) return
      if (!denied(error) && (receipt != null || !(error instanceof ApiError) || error.status === 0 || error.status >= 500)) {
        setAttempt({ ...next, version: receipt })
        setFailure('替换结果待确认。可以再次核对同一次替换。')
      } else {
        setAttempt(undefined)
        handleError(error)
      }
    } finally {
      active.current = null
      setPhase(undefined)
    }
  }

  return <Modal title="AI 写作" className="info-modal note-writing-modal" onClose={() => {
    if (active.current?.phase !== 'applying') onClose()
  }}>
    <div className="panel-body note-writing-body" aria-busy={phase != null}>
      {availability.isError && <Feedback error={problem(availability.error)} retry={() => void availability.refetch()} />}
      {!availability.isFetchedAfterMount && !availability.isError && <Feedback loading="正在核对写作权限…" />}
      {availability.isFetchedAfterMount && !availability.isError && !allowed && <Feedback error={availableMessage} />}
      {!stillCurrent && !attempt && !failure && <Feedback error="笔记已变化。请关闭窗口并重新选择文字。" />}
      {allowed && stillCurrent && !attempt && <>
        <div className="note-writing-options">
          <div>
            <label htmlFor={operationId}>写作操作</label>
            <select id={operationId} value={operation} disabled={phase != null}
              onChange={event => changeOperation(event.target.value as NoteWritingOperation)}>
              {Object.entries(operations).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </select>
          </div>
          {operation === 'TRANSLATE' && <div>
            <label htmlFor={languageId}>目标语言</label>
            <select id={languageId} value={language} disabled={phase != null}
              onChange={event => { setLanguage(event.target.value as NoteWritingLanguage); changeOperation('TRANSLATE') }}>
              {Object.entries(languages).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </select>
          </div>}
        </div>
        <div className={candidate ? 'note-writing-compare with-preview' : 'note-writing-compare'}>
          <section aria-label="原选区"><h3>原选区</h3><pre tabIndex={0}>{selection.text}</pre></section>
          {candidate && <section aria-label="生成建议"><h3>生成建议</h3><pre tabIndex={0}>{candidate.result}</pre></section>}
        </div>
        <p className="updated">{candidate ? '确认后替换原选区并保存。' : '生成时只向获准的写作模型发送已保存的选区。'}</p>
        {expired && !candidate && <p className="updated" role="status">建议已过期，可以重新生成。</p>}
        <div className="contribution-actions">
          <button type="button" className={candidate ? 'back-link' : 'primary-button'} disabled={phase != null}
            onClick={() => void generate()}>{phase === 'generating' ? '正在生成…' : candidate ? '重新生成' : '生成建议'}</button>
          {candidate && <button type="button" className="primary-button" disabled={phase != null}
            onClick={() => void apply({ candidateId: candidate.candidateId, unchanged: candidate.result === selection.text })}>
            {phase === 'applying' ? '正在替换…' : '确认替换'}</button>}
        </div>
      </>}
      {attempt && <button type="button" className="primary-button" disabled={phase != null || attempt.version == null && (!allowed || !clean)}
        onClick={() => void apply(attempt)}>核对替换结果</button>}
      {failure && <Feedback error={failure} />}
    </div>
  </Modal>
}
