import { useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowLeft, ArrowRight, FolderOpen, History, NotebookPen, Paperclip, Plus, Save, Send, Sparkles } from 'lucide-react'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note } from './data/types'
import { Feedback, Markdown } from './WorkspaceParts'
import { NoteSubmissionForm, NoteSubmissionHistory } from './NoteSubmissions'
import { NoteSources } from './NoteSources'
import type { NoteCitation } from './NoteSources'
import { NoteFiling, NoteFilters, useNoteFilters } from './NoteOrganization'
import { NoteExport } from './NoteExport'
import { NoteAttachmentManager } from './NoteAttachments'
import { NoteWriting, savedNoteSelection } from './NoteWriting'
import type { SavedNoteSelection } from './NoteWriting'
import { clearNoteDraft, readNoteDraft, writeNoteDraft } from './noteDrafts'

export const notesKey = ['notes'] as const
const noteKey = (id: number) => ['note', id] as const
const revisionsKey = (id: number) => ['note-history', id] as const
type Draft = Pick<Note, 'title' | 'content'>
type SavedDraft = Draft & { baseVersion: number }
type RestoreAttempt = { currentVersion: number; targetVersion: number; key: string }

function accessDenied(error: unknown) {
  return denied(error) || error instanceof ApiError && error.status === 401
}

function connectionUncertain(error: unknown) {
  return !(error instanceof ApiError) || error.status === 0 || error.status === 408 || error.status >= 500
}

export function NotesPanel({ notes, noteId, accountId, onSelect, status, unsaved, recoverable, read, citation }: {
  notes: Note[]; noteId?: number; onSelect: (id?: number) => void
  accountId: number; status: React.ReactNode; unsaved: React.RefObject<boolean>; recoverable: React.RefObject<boolean>
  read: (id: number) => void
  citation: NoteCitation
}) {
  const cache = useQueryClient()
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState('')
  const filters = useNoteFilters(noteId == null)
  const visibleNotes = !filters.filtered ? notes : filters.searching || filters.search.isError
    ? [] : filters.search.data?.filter(item => !item.restricted) ?? []
  const locked = useRef(false)
  const detail = useQuery({
    queryKey: noteKey(noteId ?? 0), queryFn: ({ signal }) => client.getNote(noteId!, AbortSignal.any([signal, AbortSignal.timeout(8_000)])),
    enabled: noteId != null, refetchInterval: 8_000, refetchOnMount: 'always', retry: false, gcTime: 0,
  })
  const lostAccess = detail.isError && accessDenied(detail.error)
  const retained = lostAccess ? undefined : detail.data
  const verified = !detail.isError && detail.isFetchedAfterMount
  useEffect(() => {
    if (noteId != null && (lostAccess || retained?.restricted || retained?.masked || retained?.writingBound)) clearNoteDraft(accountId, noteId)
  }, [accountId, noteId, lostAccess, retained?.restricted, retained?.masked, retained?.writingBound])

  async function create() {
    if (locked.current) return
    locked.current = true
    setCreating(true)
    setError('')
    try {
      const created = await client.createNote()
      await cache.invalidateQueries({ queryKey: notesKey })
      onSelect(created.id)
    } catch (failure) { if (!aborted(failure)) setError(problem(failure)) }
    finally { locked.current = false; setCreating(false) }
  }

  return <div className="panel-body note-panel">
    {noteId != null ? <>
      <button type="button" className="back-link" onClick={() => onSelect()}><ArrowLeft size={17} />全部笔记</button>
      {detail.isError && <Feedback error={problem(detail.error)} retry={() => void detail.refetch()} />}
      {detail.isError && !lostAccess && unsaved.current && <p className="updated" role="status">
        草稿尚未同步。{recoverable.current ? '可在同一标签页恢复。' : '请保留此页面，重新连接后继续编辑。'}
      </p>}
      {retained?.restricted ? <p className="empty">笔记来源受限，正文和历史当前不可访问。</p>
        : retained?.masked ? verified && <article className="note-revision">
          <h3>{retained.title}</h3>
          <p className="updated">内容已脱敏，仅可阅读和导出脱敏文本。</p>
          <NoteExport note={retained} enabled={verified} onUnavailable={() => void detail.refetch()} />
          <div className="note-text"><Markdown content={retained.content} /></div>
        </article>
        : retained ? <NoteEditor key={noteId} initial={retained} verified={verified} accountId={accountId}
          unsaved={unsaved} recoverable={recoverable} read={read} citation={citation} />
        : !detail.isError && <Feedback loading="正在读取笔记…" />}
    </> : <>
      <button type="button" className="primary-button note-new" disabled={creating} onClick={() => void create()}>
        <Plus size={17} />{creating ? '创建中…' : '新建笔记'}
      </button>
      {error && <Feedback error={error} />}
      <NoteFilters state={filters} />
      {!filters.filtered ? status
        : filters.searching || filters.search.isPending ? <Feedback loading="正在检索笔记…" />
          : filters.search.isError ? <Feedback error={problem(filters.search.error)} retry={() => void filters.search.refetch()} />
            : visibleNotes.length === 0 ? <p className="empty">没有匹配的笔记。</p> : null}
      {visibleNotes.map(item => <button type="button" key={item.id} className="panel-row" onClick={() => onSelect(item.id)}>
        <NotebookPen size={20} /><span className="tile-copy"><strong>{item.title}</strong>{item.updatedAt && <small>{item.updatedAt.slice(0, 10)}</small>}</span><ArrowRight size={17} />
      </button>)}
    </>}
  </div>
}

function fields(note: Note): Draft {
  return { title: note.title, content: note.content }
}

function differs(a: Draft, b: Draft) {
  return a.title !== b.title || a.content !== b.content
}

function NoteEditor({ initial, verified, accountId, unsaved, recoverable, read, citation }: {
  initial: Note; verified: boolean; accountId: number
  unsaved: React.RefObject<boolean>; recoverable: React.RefObject<boolean>; read: (id: number) => void; citation: NoteCitation
}) {
  const id = initial.id
  const cache = useQueryClient()
  const [base, setBase] = useState(initial)
  const [draft, setDraft] = useState(() => fields(initial))
  const [recovery, setRecovery] = useState<SavedDraft>()
  const [stored, setStored] = useState(false)
  const [offline, setOffline] = useState(() => !navigator.onLine)
  const [revalidating, setRevalidating] = useState(false)
  const [saving, setSaving] = useState(false)
  const [restoring, setRestoring] = useState(false)
  const [pendingRestore, setPendingRestore] = useState<RestoreAttempt>()
  const [filingOpen, setFilingOpen] = useState(false)
  const [attachmentsOpen, setAttachmentsOpen] = useState(false)
  const [writing, setWriting] = useState<SavedNoteSelection>()
  const [writingStatus, setWritingStatus] = useState('')
  const [composing, setComposing] = useState(false)
  const [error, setError] = useState('')
  const [conflicted, setConflicted] = useState(false)
  const [server, setServer] = useState<Note>()
  const [checking, setChecking] = useState(false)
  const [historyOpen, setHistoryOpen] = useState(false)
  const [revision, setRevision] = useState<number>()
  const [submission, setSubmission] = useState<Note>()
  const [preparing, setPreparing] = useState(false)
  const [submissionHistory, setSubmissionHistory] = useState(false)
  const [submissionError, setSubmissionError] = useState('')
  const [sentVersion, setSentVersion] = useState<number>()
  const submissionRecords = useRef<HTMLButtonElement>(null)
  const contentInput = useRef<HTMLTextAreaElement>(null)
  const submissionCheck = useRef<AbortController>(null)
  const lifetime = useRef<AbortController>(null)
  const busy = useRef(false)
  const composition = useRef(false)
  const latest = useRef(draft)
  const draftVersion = useRef(base.version)
  const checkedRecovery = useRef(false)
  const dirty = differs(draft, base)
  const manual = initial.origin === 'MANUAL'
  const writingBound = initial.writingBound || base.writingBound
  const canShow = verified && !revalidating
  useEffect(() => {
    if (!canShow || offline) {
      setFilingOpen(false)
      setAttachmentsOpen(false)
    }
  }, [canShow, offline])
  useEffect(() => {
    if (!canShow) {
      setWriting(undefined)
      setWritingStatus('')
    }
  }, [canShow])
  const changesPending = dirty || composing || saving || restoring || pendingRestore != null || recovery != null
  const previewText = useDeferredValue(draft.content)
  const preview = useMemo(() => previewText
    ? <Markdown content={previewText} /> : <p className="empty">笔记正文为空。</p>, [previewText])
  useEffect(() => {
    const controller = new AbortController()
    lifetime.current = controller
    const connectionChanged = () => setOffline(!navigator.onLine)
    window.addEventListener('online', connectionChanged)
    window.addEventListener('offline', connectionChanged)
    return () => {
      controller.abort()
      submissionCheck.current?.abort()
      window.removeEventListener('online', connectionChanged)
      window.removeEventListener('offline', connectionChanged)
    }
  }, [])
  useEffect(() => {
    if (!canShow) return
    if (!manual || writingBound) {
      clearNoteDraft(accountId, id)
      setRecovery(undefined)
      setStored(false)
      return
    }
    if (checkedRecovery.current) return
    checkedRecovery.current = true
    const saved = readNoteDraft(accountId, id)
    if (!saved) return
    if (differs(saved, initial)) setRecovery(saved)
    else clearNoteDraft(accountId, id)
  }, [accountId, id, initial, canShow, manual, writingBound])
  useEffect(() => {
    if (canShow && sentVersion != null) submissionRecords.current?.focus()
  }, [sentVersion, canShow])

  useLayoutEffect(() => {
    unsaved.current = changesPending
    recoverable.current = (recovery != null || dirty && stored) && pendingRestore == null && !restoring
    return () => { unsaved.current = false; recoverable.current = false }
  }, [changesPending, dirty, stored, pendingRestore, recovery, restoring, unsaved, recoverable])
  useEffect(() => {
    if (!changesPending) return
    function keepDraft(event: BeforeUnloadEvent) {
      event.preventDefault()
      event.returnValue = ''
    }
    window.addEventListener('beforeunload', keepDraft)
    return () => window.removeEventListener('beforeunload', keepDraft)
  }, [changesPending])

  const history = useQuery({
    queryKey: revisionsKey(id), queryFn: ({ signal }) => client.noteHistory(id, signal), enabled: canShow && historyOpen,
    retry: false, gcTime: 0,
  })
  const historical = useQuery({
    queryKey: [...revisionsKey(id), revision], queryFn: ({ signal }) => client.noteRevision(id, revision!, signal),
    enabled: canShow && historyOpen && revision != null && !history.isError, retry: false, gcTime: 0,
  })

  function persist(next: Draft, saved: Note) {
    if (!manual || !canShow || writingBound || saved.writingBound) return
    const unsynced = differs(next, saved)
    if (!unsynced) clearNoteDraft(accountId, id)
    const kept = unsynced && writeNoteDraft(accountId, id, { ...next, baseVersion: draftVersion.current })
    recoverable.current = kept
    setStored(kept)
  }

  function replaceDraft(next: Draft, saved = base) {
    latest.current = next
    setDraft(next)
    unsaved.current = differs(next, saved) || saving || restoring || composition.current
    persist(next, saved)
  }

  function compositionChange(value: boolean) {
    composition.current = value
    if (value) unsaved.current = true
    setComposing(value)
  }

  function synchronize(result: Note, submitted?: Draft) {
    const next = submitted && differs(latest.current, submitted) ? latest.current : fields(result)
    draftVersion.current = result.version
    setBase(result)
    replaceDraft(next, result)
    setConflicted(false)
    setServer(undefined)
    setError('')
    cache.setQueryData<Note>(noteKey(id), current => current && (current.restricted || current.version > result.version) ? current : result)
    void Promise.all([cache.invalidateQueries({ queryKey: notesKey }),
      cache.invalidateQueries({ queryKey: revisionsKey(id) })])
  }

  useEffect(() => {
    if (!canShow || busy.current || composing || recovery || pendingRestore || writing || initial.version <= base.version) return
    if (!dirty || !differs(latest.current, initial)) {
      synchronize(initial)
    } else {
      setConflicted(true)
      setServer(current => !current || current.version < initial.version ? initial : current)
    }
  }, [base.version, canShow, composing, dirty, initial, pendingRestore, recovery, saving, restoring, writing])

  function chooseRecovery(keep: boolean) {
    if (!canShow || !recovery) return
    if (keep) {
      draftVersion.current = recovery.baseVersion
      replaceDraft({ title: recovery.title, content: recovery.content })
      if (recovery.baseVersion !== base.version) {
        setConflicted(true)
        setServer(base)
      }
    } else {
      clearNoteDraft(accountId, id)
    }
    setRecovery(undefined)
  }

  function deadline() {
    const timeout = AbortSignal.timeout(10_000)
    return lifetime.current ? AbortSignal.any([lifetime.current.signal, timeout]) : timeout
  }

  async function verifyAfterDenial() {
    clearNoteDraft(accountId, id)
    setStored(false)
    setRevalidating(true)
    try {
      await cache.invalidateQueries({ queryKey: noteKey(id) })
    } finally {
      setRevalidating(false)
    }
  }

  async function fetchCurrent() {
    setChecking(true)
    try {
      const current = await client.getNote(id, deadline())
      if (current.restricted) {
        cache.setQueryData(noteKey(id), current)
        return
      }
      if (!differs(current, latest.current)) synchronize(current)
      else setServer(previous => !previous || current.version >= previous.version ? current : previous)
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure))
        if (accessDenied(failure)) await verifyAfterDenial()
      }
    } finally { setChecking(false) }
  }

  async function failed(failure: unknown) {
    if (aborted(failure)) return
    if (failure instanceof ApiError && failure.status === 409) {
      setConflicted(true)
      setServer(undefined)
      await fetchCurrent()
    } else setError(problem(failure))
    if (accessDenied(failure)) await verifyAfterDenial()
  }

  async function save(expected = base, decision = false) {
    if (!canShow || offline || recovery || pendingRestore || busy.current || composition.current || conflicted && !decision) return
    const submitted = latest.current
    if (!differs(submitted, expected)) {
      if (decision) synchronize(expected)
      return expected
    }
    if (!submitted.title.trim()) {
      setError('请输入笔记标题。草稿已保留。')
      return
    }
    busy.current = true
    setSaving(true)
    setError('')
    try {
      const result = await client.saveNote(id, { ...submitted, version: expected.version }, deadline())
      synchronize(result, submitted)
      return result
    } catch (failure) { await failed(failure) }
    finally { busy.current = false; setSaving(false) }
  }

  function submissionConflict(current: Note) {
    setSubmission(undefined)
    setConflicted(true)
    setServer(current)
    setError('笔记版本已变化。请核对服务器版本与当前草稿。')
  }

  async function startSubmission() {
    if (!canShow || offline || recovery || pendingRestore || busy.current || composition.current || conflicted || submissionCheck.current) return
    const controller = new AbortController()
    submissionCheck.current = controller
    setPreparing(true)
    setSubmissionError('')
    setSentVersion(undefined)
    try {
      const saved = await save()
      if (!saved || controller.signal.aborted) return
      const current = await client.getNote(id, AbortSignal.any([controller.signal, deadline()]))
      if (current.restricted) cache.setQueryData(noteKey(id), current)
      else if (current.version !== saved.version) submissionConflict(current)
      else if (differs(latest.current, current)) setSubmissionError('请先保存当前变更，再提交入库。')
      else setSubmission(current)
    } catch (failure) {
      if (!controller.signal.aborted) {
        setSubmissionError(problem(failure))
        if (accessDenied(failure)) await verifyAfterDenial()
      }
    } finally {
      submissionCheck.current = null
      if (!controller.signal.aborted) setPreparing(false)
    }
  }

  useEffect(() => {
    if (!canShow || offline || recovery || pendingRestore || !dirty || initial.version > base.version ||
      saving || restoring || composing || conflicted || error || preparing || writing) return
    const timer = setTimeout(() => void save(), 950)
    return () => clearTimeout(timer)
  }, [draft, base, initial.version, dirty, saving, restoring, composing, conflicted, error, preparing, canShow, offline, recovery, pendingRestore, writing])

  async function restore(version: number, retry?: RestoreAttempt) {
    if (!canShow || offline || recovery || busy.current || composition.current || conflicted || pendingRestore && !retry) return
    if (!retry && dirty && !window.confirm('恢复该版本会替换当前草稿。确定恢复？')) return
    const attempt = retry ?? { currentVersion: base.version, targetVersion: version, key: crypto.randomUUID() }
    busy.current = true
    setRestoring(true)
    setError('')
    try {
      const applied = await client.restoreNote(id, attempt.currentVersion, attempt.targetVersion, attempt.key, deadline())
      const current = await client.getNote(id, deadline())
      if (current.restricted) {
        cache.setQueryData(noteKey(id), current)
        return
      }
      if (current.version < applied.version) throw new Error('暂时无法确认恢复后的版本。')
      synchronize(current)
      setPendingRestore(undefined)
      setRevision(undefined)
    } catch (failure) {
      if (aborted(failure)) return
      if (connectionUncertain(failure)) {
        setPendingRestore(attempt)
        setError('尚未确认恢复结果。重新连接后重试，将核对同一次恢复。')
      } else {
        setPendingRestore(undefined)
        await failed(failure)
      }
    }
    finally { busy.current = false; setRestoring(false) }
  }

  const editorBlocked = restoring || pendingRestore != null || preparing || recovery != null
  const exportEnabled = canShow && !offline && !saving && !editorBlocked && !dirty && !composing && !conflicted
  const writingEnabled = exportEnabled && !submission && initial.version <= base.version
  const refreshNote = () => { void cache.invalidateQueries({ queryKey: noteKey(id) }) }

  function startWriting() {
    if (!writingEnabled || busy.current || composition.current || differs(latest.current, base) || !contentInput.current) return
    try {
      setWriting(savedNoteSelection(base, contentInput.current))
      setWritingStatus('')
    } catch (failure) {
      setWritingStatus(problem(failure))
      contentInput.current.focus()
    }
  }

  function savedWriting(saved: Note, appliedVersion: number) {
    setWriting(undefined)
    const observed = cache.getQueryData<Note>(noteKey(id))
    if (saved.restricted || observed?.restricted) {
      if (saved.restricted) cache.setQueryData(noteKey(id), saved)
      return
    }
    const current = observed && observed.version > saved.version ? observed : saved
    if (composition.current || differs(latest.current, base) && differs(latest.current, current)) {
      cache.setQueryData(noteKey(id), current)
      setConflicted(true)
      setServer(current)
      setWritingStatus('替换已保存。请核对当前草稿与服务器版本。')
      return
    }
    synchronize(current)
    const unchanged = writing?.version === appliedVersion
    setWritingStatus(unchanged
      ? current.version > appliedVersion ? '建议与原选区相同，已加载服务器最新版本。' : '建议与原选区相同，已保留原文。'
      : current.version > appliedVersion ? '替换已保存，已加载服务器最新版本。' : '已替换选区并保存。')
  }

  const savedAt = base.updatedAt && Number.isFinite(Date.parse(base.updatedAt)) ? base.updatedAt : undefined
  return <section className="note-editor" aria-label="笔记编辑器" hidden={!canShow}>
    <h3>{base.title}</h3>
    <div className="note-editor-state">
      <div className="note-save-summary">
        <span className="updated" role="status">{restoring ? '正在恢复版本…' : saving ? '正在保存…'
          : pendingRestore ? '恢复结果待确认' : recovery ? '发现未同步草稿'
            : conflicted ? '版本冲突，草稿已保留' : offline && dirty ? '无网络连接，草稿尚未同步'
              : error && dirty ? '保存失败，草稿尚未同步'
                : dirty || composing ? '有未保存变更' : '已保存 · V' + base.version}</span>
        <div className="note-saved-metadata">
          <span>仅自己可见</span>
          {writingBound && <span>写作参考资料受来源权限约束</span>}
          {savedAt && <span>上次保存 <time dateTime={savedAt}>{new Date(savedAt).toLocaleString('zh-CN')}</time></span>}
        </div>
      </div>
      <div className="contribution-actions">
        <button type="button" className="back-link" disabled={saving || editorBlocked || offline || composing || conflicted || !dirty} onClick={() => void save()}>
          <Save size={16} />立即保存
        </button>
        <button type="button" className="back-link" disabled={saving || editorBlocked || offline || composing || conflicted} onClick={() => void startSubmission()}>
          <Send size={16} />{preparing ? '正在核对版本…' : '提交入库'}
        </button>
        <button type="button" className="back-link" disabled={!canShow || offline || editorBlocked}
          onClick={() => setFilingOpen(true)}><FolderOpen size={16} />整理分类</button>
        <button type="button" className="back-link" disabled={!canShow || offline || editorBlocked}
          onClick={() => setAttachmentsOpen(true)}><Paperclip size={16} aria-hidden />管理附件</button>
        <NoteExport note={base} enabled={exportEnabled} onUnavailable={refreshNote} />
      </div>
    </div>
    {filingOpen && canShow && <NoteFiling id={id} onClose={() => setFilingOpen(false)}
      onUnavailable={refreshNote} />}
    {attachmentsOpen && canShow && !offline && <NoteAttachmentManager note={base} exportEnabled={exportEnabled}
      onClose={() => setAttachmentsOpen(false)} onUnavailable={refreshNote} />}
    {recovery && <section className="note-conflict" aria-label="草稿恢复">
      <p>此标签页保留了未同步的笔记。恢复后会继续自动保存，如有版本冲突需先处理。</p>
      <div className="contribution-actions">
        <button type="button" className="primary-button" onClick={() => chooseRecovery(true)}>恢复草稿</button>
        <button type="button" className="back-link" onClick={() => chooseRecovery(false)}>丢弃草稿</button>
      </div>
    </section>}
    {error && <Feedback error={error} />}
    {(offline || error) && dirty && <p className="updated">{stored ? '草稿可在同一标签页恢复。' : '请保留此页面。恢复连接后点击立即保存。'}</p>}
    {pendingRestore && <button type="button" className="back-link" disabled={restoring || offline}
      onClick={() => void restore(pendingRestore.targetVersion, pendingRestore)}>重试恢复</button>}
    {submissionError && <Feedback error={submissionError} />}
    <label>笔记标题<input value={draft.title} maxLength={200} disabled={editorBlocked}
      onCompositionStart={() => compositionChange(true)} onCompositionEnd={() => compositionChange(false)}
      onChange={event => { replaceDraft({ ...latest.current, title: event.target.value }); setError('') }} /></label>
    <label>正文（Markdown）<textarea ref={contentInput} value={draft.content} rows={9} maxLength={100000} disabled={editorBlocked}
      onCompositionStart={() => compositionChange(true)} onCompositionEnd={() => compositionChange(false)}
      onChange={event => { replaceDraft({ ...latest.current, content: event.target.value }); setError(''); setWritingStatus('') }} /></label>
    {manual && <div className="note-writing-entry">
      <button type="button" className="back-link" disabled={!writingEnabled}
        title={!writingEnabled ? '请先保存笔记并核对当前版本' : undefined}
        onClick={startWriting}><Sparkles size={16} aria-hidden />AI 写作</button>
      {writingStatus && <p className="updated note-writing-status" role="status">{writingStatus}</p>}
    </div>}
    {writing && canShow && <NoteWriting noteId={id} selection={writing}
      current={writingEnabled && base.version === writing.version}
      clean={exportEnabled} onClose={() => setWriting(undefined)} onRefresh={refreshNote}
      onApplied={savedWriting} />}
    {conflicted && <div className="note-conflict" role="region" aria-label="版本冲突">
      <h3>服务器已有新版本</h3>
      <p>上方保留了你的草稿。可先整理正文，再决定提交到服务器版本或采用服务器内容。</p>
      {checking ? <Feedback loading="正在读取服务器版本…" />
        : server ? <>
          <p className="updated">服务器版本 V{server.version} · {server.title}</p>
          <pre>{server.content}</pre>
          <button type="button" className="back-link" disabled={saving || editorBlocked || composing}
            onClick={() => synchronize(server)}>采用服务器版本</button>
          <button type="button" className="primary-button" disabled={saving || editorBlocked || offline || composing}
            onClick={() => void save(server, true)}>保留草稿并提交</button>
        </> : <button type="button" className="back-link" onClick={() => void fetchCurrent()}>重新读取服务器版本</button>}
    </div>}
    <details className="note-preview" open>
      <summary>Markdown 预览</summary>
      <div className="note-text">{preview}</div>
    </details>
    {initial.origin === 'CONVERSATION' && <NoteSources id={id} verified={canShow} citation={citation} />}
    <section className="upload-box" aria-label="笔记入库">
      <button ref={submissionRecords} type="button" className="back-link" aria-expanded={submissionHistory} onClick={() => setSubmissionHistory(open => !open)}>入库记录</button>
      {sentVersion != null && <p className="updated" role="status">笔记 V{sentVersion} 的送审已登记，可在下方查看处理状态。</p>}
      {submissionHistory && canShow && <NoteSubmissionHistory id={id} read={read} />}
    </section>
    {submission && canShow && <NoteSubmissionForm saved={submission} onClose={() => setSubmission(undefined)}
      onChanged={submissionConflict} onRestricted={current => cache.setQueryData(noteKey(id), current)}
      onSent={version => { setSubmission(undefined); setSentVersion(version); setSubmissionHistory(true) }} />}
    <div className="note-history">
      <button type="button" className="back-link" aria-expanded={historyOpen} onClick={() => setHistoryOpen(!historyOpen)}>
        <History size={16} />版本历史
      </button>
      {historyOpen && <section aria-label="版本历史">
        {history.isError ? <Feedback error={problem(history.error)} retry={() => void history.refetch()} />
          : history.isPending ? <Feedback loading="正在读取历史版本…" /> : !history.data.length
            ? <p className="empty">暂无历史版本。</p>
            : history.data.map(item => <button key={item.version} type="button" className="panel-row"
              aria-pressed={revision === item.version} onClick={() => setRevision(item.version)}>
              <span className="source-tag">V{item.version}</span><span className="tile-copy">
                <strong>{item.title}</strong><small>{new Date(item.createdAt).toLocaleString('zh-CN')}</small>
              </span><ArrowRight size={17} />
            </button>)}
        {revision != null && !history.isError && (historical.isError
          ? <Feedback error={problem(historical.error)} retry={() => void historical.refetch()} />
          : historical.isPending ? <Feedback loading="正在读取历史正文…" />
          : historical.data && !historical.data.restricted && <div className="note-revision">
            <h3>正在预览 V{historical.data.version} · {historical.data.title}</h3>
            <div className="note-text"><Markdown content={historical.data.content} /></div>
            <button type="button" className="back-link" disabled={saving || editorBlocked || offline || composing || conflicted || base.version === historical.data.version}
              onClick={() => void restore(historical.data!.version)}>恢复此版本</button>
          </div>)}
      </section>}
    </div>
  </section>
}

