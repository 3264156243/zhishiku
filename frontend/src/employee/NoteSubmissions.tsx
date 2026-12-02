import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { FileText } from 'lucide-react'
import { client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Library, Note } from './data/types'
import { canImport } from './Uploads'
import { Feedback, Modal } from './WorkspaceParts'

export const submissionsKey = (id: number) => ['note-submissions', id] as const
export const canReceiveNote = (library: Library) => canImport(library) && library.libraryType !== 'PERSONAL'

const states: Record<string, string> = {
  PENDING: '待审核', DRAFT: '已退回', PUBLISHED: '已发布', ARCHIVED: '已归档',
}

export function NoteSubmissionHistory({ id, read }: { id: number; read: (id: number) => void }) {
  const history = useQuery({
    queryKey: submissionsKey(id),
    queryFn: ({ signal }) => client.noteSubmissions(id, signal),
    refetchInterval: 5_000,
  })
  if (history.isError) return <Feedback error={problem(history.error)} retry={() => void history.refetch()} />
  if (history.isPending) return <Feedback loading="正在读取入库记录…" />
  if (!history.data.length) return <p className="empty">暂无入库记录。</p>
  return <div aria-label="入库记录">
    {history.data.map(item => <button type="button" key={item.documentId} className="panel-row" onClick={() => read(item.documentId)}>
      <FileText size={17} />
      <span className="tile-copy">
        <strong>{item.libraryName}</strong>
        <small>笔记 V{item.noteVersion} · {new Date(item.submittedAt).toLocaleString('zh-CN')}</small>
      </span>
      <span className="source-tag">{states[item.status] ?? item.status}</span>
    </button>)}
  </div>
}

export function NoteSubmissionForm({ saved, libraries, onClose, onSent, onChanged, onRestricted }: {
  saved: Note; libraries: Library[]; onClose: () => void; onSent: (version: number) => void
  onChanged: (current: Note) => void; onRestricted: (current: Note) => void
}) {
  const cache = useQueryClient()
  const choices = libraries.filter(canReceiveNote)
  const [libraryId, setLibraryId] = useState<number>()
  const [error, setError] = useState('')
  const [pending, setPending] = useState(false)
  const operation = useRef<AbortController>(null)
  const target = choices.find(item => item.id === libraryId)
  useEffect(() => () => operation.current?.abort(), [])

  function check(current: Note) {
    if (current.restricted) {
      onRestricted(current)
      return false
    }
    if (current.version !== saved.version) {
      onChanged(current)
      return false
    }
    return true
  }

  async function submit() {
    if (!target || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setPending(true)
    setError('')
    const { signal } = controller
    try {
      if (!check(await client.getNote(saved.id, signal))) return
      const receipt = await client.submitNote(saved.id, saved.version, target.id, signal)
      signal.throwIfAborted()
      onSent(receipt.noteVersion)
      for (const queryKey of [submissionsKey(saved.id), ['my-reviews'], ['documents', target.id], ['workspace-signals']]) {
        void cache.invalidateQueries({ queryKey })
      }
    } catch (failure) {
      if (signal.aborted) return
      if (failure instanceof ApiError && failure.status === 409) {
        try {
          if (!check(await client.getNote(saved.id, signal))) return
        } catch {
          if (signal.aborted) return
          void cache.invalidateQueries({ queryKey: ['note', saved.id] })
        }
      }
      if (denied(failure)) {
        for (const queryKey of [['note', saved.id], submissionsKey(saved.id), ['libraries']]) {
          void cache.invalidateQueries({ queryKey })
        }
      }
      setError(problem(failure))
    } finally {
      operation.current = null
      if (!signal.aborted) setPending(false)
    }
  }

  const close = () => { if (!operation.current) onClose() }
  return <Modal title="提交入库" className="info-modal" onClose={close}>
    <div className="panel-body">
      <form className="note-editor" onSubmit={event => { event.preventDefault(); void submit() }}>
        <p className="updated">将已保存的 V{saved.version} 提交审核。后续修改需另行提交。</p>
        <label className="contribution-select">目标共享库
          <select required disabled={pending || !choices.length} value={target?.id ?? ''}
            onChange={event => { setLibraryId(Number(event.target.value) || undefined); setError('') }}>
            <option value="">选择知识库</option>
            {choices.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
          </select>
        </label>
        {!choices.length && <p className="empty">当前没有可编辑的活动共享库。</p>}
        {error && <Feedback error={error} />}
        <div className="contribution-actions">
          <button className="primary-button" type="submit" disabled={pending || !target}>{pending ? '正在提交…' : '提交审核'}</button>
          <button className="back-link" type="button" disabled={pending} onClick={close}>取消</button>
        </div>
      </form>
    </div>
  </Modal>
}

