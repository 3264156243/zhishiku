import { useEffect, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { FileText, Search } from 'lucide-react'
import { NoteExport, saveNoteDownload } from './NoteExport'
import { Feedback, Modal } from './WorkspaceParts'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note, NoteAttachment, SearchResult } from './data/types'
import './NoteAttachments.css'

function deadline(signal: AbortSignal, milliseconds = 10_000) {
  return AbortSignal.any([signal, AbortSignal.timeout(milliseconds)])
}

export function NoteAttachmentManager({ note, exportEnabled, onClose, onUnavailable }: {
  note: Note; exportEnabled: boolean; onClose: () => void; onUnavailable: () => void
}) {
  const [term, setTerm] = useState('')
  const [settled, setSettled] = useState('')
  const [composing, setComposing] = useState(false)
  const [working, setWorking] = useState(false)
  const [feedback, setFeedback] = useState<{ text: string; error?: boolean }>()
  const pending = useRef<AbortController>(null)
  const candidate = term.trim()
  const query = candidate === settled && !composing ? settled : ''

  const attachments = useQuery({
    queryKey: ['note-attachments', note.id],
    queryFn: ({ signal }) => client.noteAttachments(note.id, deadline(signal)),
    refetchInterval: 5_000, refetchOnMount: 'always', retry: false, gcTime: 0,
  })
  const current = attachments.isFetchedAfterMount && !attachments.isError ? attachments.data : undefined
  const search = useQuery({
    queryKey: ['note-attachment-picker', note.id, query],
    queryFn: ({ signal }) => client.quickSearch(query, [], signal),
    enabled: !!current && !!query, refetchInterval: 5_000, retry: false, gcTime: 0,
  })
  const results = query && search.isFetchedAfterMount && !search.isError ? search.data?.items : undefined

  useEffect(() => () => pending.current?.abort(), [])
  useEffect(() => {
    if (!candidate || composing) return
    const timer = setTimeout(() => setSettled(candidate), 250)
    return () => clearTimeout(timer)
  }, [candidate, composing])

  async function act(action: (signal: AbortSignal) => Promise<void>, message: string, mutation = true) {
    if (!current || pending.current) return
    const controller = new AbortController()
    pending.current = controller
    setWorking(true)
    setFeedback(undefined)
    let refresh = mutation
    try {
      await action(deadline(controller.signal, mutation ? 15_000 : 60_000))
      if (!controller.signal.aborted) setFeedback({ text: message })
    } catch (error) {
      if (controller.signal.aborted || aborted(error)) return
      const changed = error instanceof ApiError && error.status === 409
      setFeedback({ error: true, text: changed ? error.message || '资料或附件列表已变化，请核对后重试。' : problem(error) })
      if ((changed || denied(error)) && query) void search.refetch()
      refresh = refresh || changed || denied(error)
    } finally {
      if (!controller.signal.aborted) {
        if (refresh) await attachments.refetch()
        pending.current = null
        setWorking(false)
      }
    }
  }

  function add(item: SearchResult) {
    if (!current) return
    void act(async signal => {
      const source = await client.getDocument(item.id, signal)
      const revision = source.contentRevision
      if (source.version !== item.version || revision == null || revision < 1)
        throw new ApiError(409, '资料版本已变化，请核对后重试。')
      await client.addNoteAttachment(note.id, { version: current.version, documentId: item.id, revision }, signal)
    }, '笔记已关联该资料版本。')
  }

  function remove(item: NoteAttachment) {
    if (!current) return
    void act(async signal => {
      await client.removeNoteAttachment(note.id, item.id, current.version, signal)
    }, '已从笔记移除附件。')
  }

  function download(item: NoteAttachment) {
    void act(async signal => {
      const file = await client.downloadNoteAttachment(note.id, item.id, signal)
      signal.throwIfAborted()
      saveNoteDownload(file)
    }, '已开始下载附件。', false)
  }

  function verifyAfterExport() {
    void attachments.refetch()
    onUnavailable()
  }

  return <Modal title="笔记附件" className="info-modal note-attachment-modal" onClose={() => {
    if (!pending.current) onClose()
  }}>
    <div className="panel-body note-attachment-body">
      {attachments.isError ? <Feedback error={problem(attachments.error)} retry={() => void attachments.refetch()} />
        : !current ? <Feedback loading="正在读取附件…" /> : <>
          <section aria-label="已添加的附件">
            <h3>已添加</h3>
            {current.attachments.length === 0 ? <p className="updated">尚未添加附件。</p> : <ul className="note-attachment-list">
              {current.attachments.map(item => <li key={item.id}>
                <div className="note-attachment-title">
                  <FileText size={17} aria-hidden="true" />
                  <span>
                    <strong>{item.available ? item.title : '附件当前不可用'}</strong>
                    {item.available && <small>资料版本 {item.revision}{!item.canDownload && ' · 无下载权限'}</small>}
                  </span>
                </div>
                <div className="note-attachment-buttons">
                  {item.canDownload && <button type="button" className="back-link" disabled={working}
                    aria-label={`下载附件：${item.title}`} onClick={() => download(item)}>下载</button>}
                  <button type="button" className="back-link" disabled={working}
                    aria-label={item.available ? `移除附件：${item.title}` : '移除不可用附件'} onClick={() => remove(item)}>移除</button>
                </div>
              </li>)}
            </ul>}
            {current.attachments.length > 0 && <div className="note-attachment-export">
              {note.archiveRestricted ? <small>脱敏模式下不提供附件原件包。</small> :
                <NoteExport note={note} enabled={exportEnabled && !working} format="zip" attachmentVersion={current.version}
                  onUnavailable={verifyAfterExport} />}
              <small>包含笔记与当前可下载的附件。</small>
            </div>}
          </section>
          <section aria-label="添加知识库附件">
            <h3>从知识库添加</h3>
            <label className="note-attachment-search">
              <Search size={17} aria-hidden="true" />
              <input type="search" aria-label="搜索知识库资料" placeholder="输入资料标题或关键词" value={term}
                maxLength={256} onChange={event => setTerm(event.target.value)}
                onCompositionStart={() => setComposing(true)} onCompositionEnd={() => setComposing(false)} />
            </label>
            {working && <Feedback loading="正在处理附件…" />}
            {feedback?.error ? <Feedback error={feedback.text} /> : feedback && <p className="updated" role="status">{feedback.text}</p>}
            {candidate && !composing && (!query || search.isPending) && <Feedback loading="正在搜索资料…" />}
            {query && search.isError && <Feedback error={problem(search.error)} retry={() => void search.refetch()} />}
            {results?.length === 0 && <p className="updated">未找到匹配的资料，可换个关键词。</p>}
            {results && results.length > 0 && <ul className="note-attachment-list" aria-label="可添加的资料">
              {results.map(item => <li key={item.id}>
                  <div className="note-attachment-title">
                    <FileText size={17} aria-hidden="true" />
                    <span><strong>{item.title}</strong><small>{item.filename}</small></span>
                  </div>
                  <button type="button" className="back-link" disabled={working}
                    aria-label={`添加附件：${item.title}`} onClick={() => add(item)}>添加附件</button>
                </li>)}
            </ul>}
          </section>
        </>}
    </div>
  </Modal>
}
