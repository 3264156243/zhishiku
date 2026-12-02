import { useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowLeft, ArrowRight, History, NotebookPen, Plus, Save, Send } from 'lucide-react'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note } from './data/types'
import { Feedback, Markdown } from './WorkspaceParts'
import { NoteSubmissionForm, NoteSubmissionHistory } from './NoteSubmissions'
import { NoteSources } from './NoteSources'
import type { NoteCitation } from './NoteSources'

export const notesKey = ['notes'] as const
const noteKey = (id: number) => ['note', id] as const
const revisionsKey = (id: number) => ['note-history', id] as const
type Draft = Pick<Note, 'title' | 'content'>

export function NotesPanel({ notes, noteId, onSelect, status, unsaved, read, citation }: {
  notes: Note[]; noteId?: number; onSelect: (id?: number) => void
  status: React.ReactNode; unsaved: React.RefObject<boolean>
  read: (id: number) => void
  citation: NoteCitation
}) {
  const cache = useQueryClient()
  const [creating, setCreating] = useState(false)
  const [error, setError] = useState('')
  const locked = useRef(false)
  const detail = useQuery({
    queryKey: noteKey(noteId ?? 0), queryFn: ({ signal }) => client.getNote(noteId!, signal),
    enabled: noteId != null, refetchInterval: 8_000,
  })
  const retained = detail.isError && detail.error instanceof ApiError && [401, 403, 404].includes(detail.error.status)
    ? undefined : detail.data
  const verified = !detail.isError && detail.isFetchedAfterMount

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
      {retained?.restricted ? <p className="empty">笔记来源受限，正文和历史当前不可访问。</p>
        : retained ? <NoteEditor key={noteId} initial={retained} verified={verified} unsaved={unsaved} read={read} citation={citation} />
        : !detail.isError && <Feedback loading="正在读取笔记…" />}
    </> : <>
      <button type="button" className="primary-button note-new" disabled={creating} onClick={() => void create()}>
        <Plus size={17} />{creating ? '创建中…' : '新建笔记'}
      </button>
      {error && <Feedback error={error} />}
      {status}
      {notes.map(item => <button type="button" key={item.id} className="panel-row" onClick={() => onSelect(item.id)}>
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

function NoteEditor({ initial, verified, unsaved, read, citation }: {
  initial: Note; verified: boolean; unsaved: React.RefObject<boolean>; read: (id: number) => void; citation: NoteCitation
}) {
  const id = initial.id
  const cache = useQueryClient()
  const [base, setBase] = useState(initial)
  const [draft, setDraft] = useState(() => fields(initial))
  const [saving, setSaving] = useState(false)
  const [restoring, setRestoring] = useState(false)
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
  const submissionCheck = useRef<AbortController>(null)
  const busy = useRef(false)
  const composition = useRef(false)
  const latest = useRef(draft)
  const dirty = differs(draft, base)
  const previewText = useDeferredValue(draft.content)
  const preview = useMemo(() => previewText
    ? <Markdown content={previewText} /> : <p className="empty">笔记正文为空。</p>, [previewText])
  useEffect(() => () => submissionCheck.current?.abort(), [])
  useEffect(() => {
    if (verified && sentVersion != null) submissionRecords.current?.focus()
  }, [sentVersion, verified])

  useLayoutEffect(() => {
    unsaved.current = dirty || composing || saving || restoring
    return () => { unsaved.current = false }
  }, [dirty, composing, saving, restoring, unsaved])
  useEffect(() => {
    if (!dirty && !composing && !saving && !restoring) return
    function keepDraft(event: BeforeUnloadEvent) {
      event.preventDefault()
      event.returnValue = ''
    }
    window.addEventListener('beforeunload', keepDraft)
    return () => window.removeEventListener('beforeunload', keepDraft)
  }, [dirty, composing, saving, restoring])

  const history = useQuery({
    queryKey: revisionsKey(id), queryFn: ({ signal }) => client.noteHistory(id, signal), enabled: verified && historyOpen,
  })
  const historical = useQuery({
    queryKey: [...revisionsKey(id), revision], queryFn: ({ signal }) => client.noteRevision(id, revision!, signal),
    enabled: verified && historyOpen && revision != null && !history.isError,
  })

  function replaceDraft(next: Draft) {
    latest.current = next
    setDraft(next)
    unsaved.current = differs(next, base) || saving || restoring || composition.current
  }

  function compositionChange(value: boolean) {
    composition.current = value
    if (value) unsaved.current = true
    setComposing(value)
  }

  function synchronize(result: Note, submitted?: Draft) {
    setBase(result)
    if (!submitted || !differs(latest.current, submitted)) replaceDraft(fields(result))
    setConflicted(false)
    setServer(undefined)
    setError('')
    cache.setQueryData(noteKey(id), result)
    void Promise.all([cache.invalidateQueries({ queryKey: notesKey }),
      cache.invalidateQueries({ queryKey: revisionsKey(id) })])
  }

  async function fetchCurrent() {
    setChecking(true)
    try {
      const current = await client.getNote(id)
      if (current.restricted) {
        cache.setQueryData(noteKey(id), current)
        return
      }
      setServer(current)
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure))
        if (denied(failure)) void cache.invalidateQueries({ queryKey: noteKey(id) })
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
    if (denied(failure)) void cache.invalidateQueries({ queryKey: noteKey(id) })
  }

  async function save(expected = base, decision = false) {
    if (!verified || busy.current || composition.current || conflicted && !decision) return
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
      const result = await client.saveNote(id, { ...submitted, version: expected.version })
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
    if (!verified || busy.current || composition.current || conflicted || submissionCheck.current) return
    const controller = new AbortController()
    submissionCheck.current = controller
    setPreparing(true)
    setSubmissionError('')
    setSentVersion(undefined)
    try {
      const saved = await save()
      if (!saved || controller.signal.aborted) return
      const current = await client.getNote(id, controller.signal)
      if (current.restricted) cache.setQueryData(noteKey(id), current)
      else if (current.version !== saved.version) submissionConflict(current)
      else if (differs(latest.current, current)) setSubmissionError('请先保存当前变更，再提交入库。')
      else setSubmission(current)
    } catch (failure) {
      if (!controller.signal.aborted) {
        setSubmissionError(problem(failure))
        if (denied(failure)) void cache.invalidateQueries({ queryKey: noteKey(id) })
      }
    } finally {
      submissionCheck.current = null
      if (!controller.signal.aborted) setPreparing(false)
    }
  }

  useEffect(() => {
    if (!verified || !dirty || saving || restoring || composing || conflicted || error || preparing) return
    const timer = setTimeout(() => void save(), 950)
    return () => clearTimeout(timer)
  }, [draft, base, dirty, saving, restoring, composing, conflicted, error, preparing, verified])

  async function restore(version: number) {
    if (!verified || busy.current || composition.current || conflicted || dirty && !window.confirm('恢复该版本会替换当前草稿。确定恢复？')) return
    busy.current = true
    setRestoring(true)
    setError('')
    try {
      synchronize(await client.restoreNote(id, base.version, version))
      setRevision(undefined)
    } catch (failure) { await failed(failure) }
    finally { busy.current = false; setRestoring(false) }
  }

  return <section className="note-editor" aria-label="笔记编辑器" hidden={!verified}>
    <h3>{base.title}</h3>
    <div className="note-editor-state">
      <span className="updated" role="status">{restoring ? '正在恢复版本…' : saving ? '正在保存…'
        : conflicted ? '版本冲突，草稿已保留' : error ? '保存失败，草稿已保留'
          : dirty || composing ? '有未保存变更' : '已保存 · V' + base.version}</span>
      <div className="contribution-actions">
        <button type="button" className="back-link" disabled={saving || restoring || composing || conflicted || preparing || !dirty} onClick={() => void save()}>
          <Save size={16} />立即保存
        </button>
        <button type="button" className="back-link" disabled={saving || restoring || composing || conflicted || preparing} onClick={() => void startSubmission()}>
          <Send size={16} />{preparing ? '正在核对版本…' : '提交入库'}
        </button>
      </div>
    </div>
    {error && <Feedback error={error} />}
    {submissionError && <Feedback error={submissionError} />}
    <label>笔记标题<input value={draft.title} maxLength={200} disabled={restoring || preparing}
      onCompositionStart={() => compositionChange(true)} onCompositionEnd={() => compositionChange(false)}
      onChange={event => { replaceDraft({ ...latest.current, title: event.target.value }); setError('') }} /></label>
    <label>正文（Markdown）<textarea value={draft.content} rows={9} maxLength={100000} disabled={restoring || preparing}
      onCompositionStart={() => compositionChange(true)} onCompositionEnd={() => compositionChange(false)}
      onChange={event => { replaceDraft({ ...latest.current, content: event.target.value }); setError('') }} /></label>
    {conflicted && <div className="note-conflict" role="region" aria-label="版本冲突">
      <h3>服务器已有新版本</h3>
      <p>上方保留了你的草稿。可先整理正文，再决定提交到服务器版本或采用服务器内容。</p>
      {checking ? <Feedback loading="正在读取服务器版本…" />
        : server ? <>
          <p className="updated">服务器版本 V{server.version} · {server.title}</p>
          <pre>{server.content}</pre>
          <button type="button" className="back-link" disabled={saving || composing}
            onClick={() => synchronize(server)}>采用服务器版本</button>
          <button type="button" className="primary-button" disabled={saving || composing}
            onClick={() => void save(server, true)}>保留草稿并提交</button>
        </> : <button type="button" className="back-link" onClick={() => void fetchCurrent()}>重新读取服务器版本</button>}
    </div>}
    <details className="note-preview" open>
      <summary>Markdown 预览</summary>
      <div className="note-text">{preview}</div>
    </details>
    {initial.origin === 'CONVERSATION' && <NoteSources id={id} verified={verified} citation={citation} />}
    <section className="upload-box" aria-label="笔记入库">
      <button ref={submissionRecords} type="button" className="back-link" aria-expanded={submissionHistory} onClick={() => setSubmissionHistory(open => !open)}>入库记录</button>
      {sentVersion != null && <p className="updated" role="status">笔记 V{sentVersion} 的送审已登记，可在下方查看处理状态。</p>}
      {submissionHistory && verified && <NoteSubmissionHistory id={id} read={read} />}
    </section>
    {submission && verified && <NoteSubmissionForm saved={submission} onClose={() => setSubmission(undefined)}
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
            <button type="button" className="back-link" disabled={saving || restoring || composing || conflicted || base.version === historical.data.version}
              onClick={() => void restore(historical.data!.version)}>恢复此版本</button>
          </div>)}
      </section>}
    </div>
  </section>
}

