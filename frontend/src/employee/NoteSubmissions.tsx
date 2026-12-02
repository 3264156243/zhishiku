import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowUpRight, FileText } from 'lucide-react'
import { client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note, NoteSubmission } from './data/types'
import { AccessRequestForm } from './AccessRequestForm'
import { Feedback, Modal } from './WorkspaceParts'
import './NoteSubmissions.css'

export const submissionsKey = (id: number) => ['note-submissions', id] as const
const targetsKey = (id: number, version: number) => ['note-submission-targets', id, version] as const

const states: Record<string, string> = {
  PENDING: '待审核', DRAFT: '已退回', PUBLISHED: '已发布', ARCHIVED: '已归档',
}

function deadline(signal: AbortSignal, milliseconds = 8000) {
  return AbortSignal.any([signal, AbortSignal.timeout(milliseconds)])
}

export function NoteSubmissionHistory({ id, read }: { id: number; read: (id: number) => void }) {
  const history = useQuery({
    queryKey: submissionsKey(id),
    queryFn: ({ signal }) => client.noteSubmissions(id, deadline(signal)),
    refetchInterval: 5000, refetchOnMount: 'always', retry: false, gcTime: 0,
  })
  return <section className="note-submission-record" aria-label="入库记录">
    {history.isError ? <Feedback error={problem(history.error)} retry={() => void history.refetch()} />
      : !history.isFetchedAfterMount || !history.data ? <Feedback loading="正在核对入库记录…" />
      : !history.data.length ? <p className="empty">暂无当前可访问的入库记录。</p>
      : <ul className="note-submission-list">
        {history.data.map(item => <li key={item.documentId}>
          <div className="note-submission-record-title">
            <FileText size={17} aria-hidden />
            <strong>{item.libraryName}</strong>
            <span className="source-tag">{states[item.status] ?? '待核对'}</span>
          </div>
          <small>笔记 V{item.noteVersion} · <time dateTime={item.submittedAt}>{new Date(item.submittedAt).toLocaleString('zh-CN')}</time></small>
          {item.status === 'DRAFT' && item.reviewReason && <p>退回意见 · {item.reviewReason}</p>}
          <button type="button" className="back-link" onClick={() => read(item.documentId)}>
            查看资料<ArrowUpRight size={15} aria-hidden />
          </button>
        </li>)}
      </ul>}
  </section>
}

export function NoteSubmissionForm({ saved, onClose, onSent, onChanged, onRestricted }: {
  saved: Note; onClose: () => void; onSent: (version: number) => void
  onChanged: (current: Note) => void; onRestricted: (current: Note) => void
}) {
  const cache = useQueryClient()
  const [libraryId, setLibraryId] = useState<number>()
  const [requestTarget, setRequestTarget] = useState<number>()
  const [requestMessage, setRequestMessage] = useState('')
  const [error, setError] = useState('')
  const [phase, setPhase] = useState<'checking' | 'submitting' | 'reconciling'>()
  const operation = useRef<AbortController>(null)
  const targetQueryKey = targetsKey(saved.id, saved.version)
  const targets = useQuery({
    queryKey: targetQueryKey,
    queryFn: ({ signal }) => client.noteSubmissionTargets(saved.id, saved.version, deadline(signal)),
    retry: false, gcTime: 0, refetchOnMount: 'always', refetchInterval: 5000,
  })
  const choices = targets.isFetchedAfterMount && !targets.isError ? targets.data : undefined
  const target = choices?.find(item => item.id === libraryId)
  const pending = phase != null
  const versionChanged = targets.error instanceof ApiError && targets.error.status === 409
  useEffect(() => () => operation.current?.abort(), [])
  useEffect(() => {
    if (denied(targets.error)) void cache.invalidateQueries({ queryKey: ['note', saved.id] })
  }, [cache, saved.id, targets.error])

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

  function sent(receipt: NoteSubmission) {
    for (const queryKey of [
      submissionsKey(saved.id), ['my-reviews'], ['documents', receipt.libraryId], ['workspace-signals'],
    ]) void cache.invalidateQueries({ queryKey })
    onSent(receipt.noteVersion)
  }

  async function submit() {
    if (!target?.canSubmit || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setPhase('checking')
    setError('')
    const { signal } = controller
    let submitted = false
    try {
      if (!check(await client.getNote(saved.id, deadline(signal)))) return
      setPhase('submitting')
      submitted = true
      const receipt = await client.submitNote(saved.id, saved.version, target.id, deadline(signal, 12000))
      signal.throwIfAborted()
      sent(receipt)
    } catch (failure) {
      if (signal.aborted) return
      if (submitted && (!(failure instanceof ApiError) || !failure.status || failure.status >= 500)) {
        setPhase('reconciling')
        try {
          const records = await client.noteSubmissions(saved.id, deadline(signal))
          signal.throwIfAborted()
          const receipt = records.find(item => item.libraryId === target.id && item.noteVersion === saved.version)
          if (receipt) { sent(receipt); return }
          setError('目前未查到该版本的入库回执。可再次提交同一版本，系统会合并重复请求。')
        } catch (queryFailure) {
          if (signal.aborted) return
          setError('暂时无法核对入库回执。恢复连接后可重试，同一版本和目标库会复用原记录。')
          if (denied(queryFailure)) void cache.invalidateQueries({ queryKey: ['note', saved.id] })
        }
        return
      }
      if (failure instanceof ApiError && failure.status === 409) {
        try {
          if (!check(await client.getNote(saved.id, deadline(signal)))) return
        } catch {
          if (signal.aborted) return
          void cache.invalidateQueries({ queryKey: ['note', saved.id] })
        }
      }
      if (denied(failure)) {
        for (const queryKey of [['note', saved.id], submissionsKey(saved.id), ['libraries'], targetQueryKey]) {
          void cache.invalidateQueries({ queryKey })
        }
      }
      setError(problem(failure))
    } finally {
      operation.current = null
      if (!signal.aborted) setPhase(undefined)
    }
  }

  function permissionRequested(existing = false) {
    setRequestTarget(undefined)
    setRequestMessage(existing
      ? '该库已有待审批申请。可在个人任务的「我的访问申请」查看进度。'
      : '编辑权限申请已提交。可在个人任务的「我的访问申请」查看进度，权限生效后再送审。')
    for (const queryKey of [['my-requests'], ['libraries'], targetQueryKey]) void cache.invalidateQueries({ queryKey })
  }

  const close = () => { if (!operation.current) onClose() }
  if (requestTarget != null) return <AccessRequestForm editLibraryId={requestTarget}
    onClose={() => setRequestTarget(undefined)} onSubmitted={() => permissionRequested()}
    onExisting={() => permissionRequested(true)} />

  return <Modal title="提交入库" className="info-modal" onClose={close}>
    <div className="panel-body">
      <form className="note-editor note-submission-form" onSubmit={event => { event.preventDefault(); void submit() }}>
        <p>将已保存的 <strong>笔记 V{saved.version}</strong> 交由知识库审核。审核通过后才发布。</p>
        <p className="updated">{saved.writingBound
          ? '审核人和读者都需要原参考资料权限。入库后仍会核对原资料版本和有效期。'
          : saved.origin === 'CONVERSATION'
            ? '提交版本保留 AI 来源与引用。引用的权限或有效期变化后，入库资料仍受限制。'
            : '提交时保留当前版本，笔记之后的修改需要另行送审。'}</p>
        <label className="contribution-select">目标共享库
          <select required disabled={pending || !choices?.length} value={target?.id ?? ''}
            onChange={event => { setLibraryId(Number(event.target.value) || undefined); setError(''); setRequestMessage('') }}>
            <option value="">选择知识库</option>
            {choices?.map(item => <option key={item.id} value={item.id}>
              {item.name}{item.canSubmit ? '' : ' · 需编辑权限'}
            </option>)}
          </select>
        </label>
        {versionChanged ? <Feedback error="笔记版本已变化。请取消并重新打开提交，以核对当前版本。" />
          : targets.isError ? <Feedback error={problem(targets.error)} retry={() => void targets.refetch()} />
          : !choices ? <Feedback loading="正在核对可选知识库…" />
          : choices.length === 0 ? <p className="empty">当前没有可选的活动共享库。</p>
          : !target && libraryId != null ? <p className="empty">原目标库已不可选，请重新选择。</p>
          : target?.canRequestEdit ? <p className="updated">请向库负责人获取访问码，申请临时编辑权限。</p>
          : target && !target.canSubmit ? <p className="updated">该库需要编辑权限，当前未开放临时申请。请联系库负责人。</p> : null}
        {requestMessage && <p className="updated" role="status">{requestMessage}</p>}
        {phase === 'reconciling' && <Feedback loading="正在核对是否已收到本次送审…" />}
        {error && <Feedback error={error} />}
        <div className="contribution-actions">
          {target?.canRequestEdit ? <button type="button" className="primary-button" disabled={pending}
            onClick={() => setRequestTarget(target.id)}>申请临时编辑权限</button>
            : <button className="primary-button" type="submit" disabled={pending || !target?.canSubmit}>
              {phase === 'checking' ? '正在核对版本…' : pending ? '正在处理…' : '提交审核'}
            </button>}
          <button className="back-link" type="button" disabled={pending} onClick={close}>取消</button>
        </div>
      </form>
    </div>
  </Modal>
}

