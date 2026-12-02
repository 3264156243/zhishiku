import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { FileText } from 'lucide-react'
import { client, denied, problem } from './data/api'
import type { DocumentSummary, Library, PersonalReview, ReviewGuidance } from './data/types'
import { canImport, Uploads } from './Uploads'
import { Feedback } from './WorkspaceParts'

const processingStates: Record<string, string> = {
  QUEUED: '等待解析', PENDING: '等待解析', RUNNING: '正在解析', PROCESSING: '正在解析',
  RETRY: '等待重试', RETRY_WAIT: '等待重试', FAILED: '解析失败', CANCELLED: '解析已取消', SUCCEEDED: '解析完成',
}

function documentState(document: DocumentSummary) {
  if (document.status === 'PUBLISHED') return '已发布'
  if (document.status === 'PENDING') return '待审核'
  if (document.parseState === 'READY' && document.status === 'DRAFT') return '可阅读草稿'
  return processingStates[document.parseState ?? ''] ?? '等待处理'
}

export function ReviewerGuidance({ guidance }: { guidance: ReviewGuidance }) {
  return <div className="review-guidance">
    <small>{guidance.reviewers.length ? '可处理人员 · ' + guidance.reviewers.join('、') : '暂无可处理人员'}</small>
    {guidance.reason && <p>已退回 · {guidance.reason}</p>}
  </div>
}

export function ReviewRecordDetails({ item, onRead }: { item: PersonalReview; onRead: (id: number) => void }) {
  const guidance = useQuery({
    queryKey: ['review-guidance', item.documentId, item.revision],
    queryFn: ({ signal }) => client.reviewGuidance(item.documentId, signal, item.revision),
  })
  if (guidance.isError) return <Feedback error={problem(guidance.error)} retry={() => void guidance.refetch()} />
  if (guidance.isPending) return <Feedback loading="正在读取审核指引…" />
  return <>
    <ReviewerGuidance guidance={guidance.data} />
    <button className="back-link" type="button" onClick={() => onRead(item.documentId)}>阅读资料</button>
  </>
}

function ContributionDetails({ id, library, userId, onRead }: {
  id: number; library: Library; userId: number; onRead: (id: number) => void
}) {
  const cache = useQueryClient()
  const documentKey = ['contribution-document', id] as const
  const taskKey = ['processing-task', id] as const
  const guidanceKey = ['review-guidance', id, 0] as const
  const document = useQuery({
    queryKey: documentKey, queryFn: ({ signal }) => client.getDocument(id, signal), refetchInterval: 5_000,
  })
  const record = document.isError || document.data?.authorId !== userId || document.data?.libraryId !== library.id
    ? undefined : document.data
  const task = useQuery({
    queryKey: taskKey, queryFn: ({ signal }) => client.processingTask(id, signal), enabled: !!record, refetchInterval: 5_000,
  })
  const personal = library.libraryType === 'PERSONAL'
  const guidance = useQuery({
    queryKey: guidanceKey, queryFn: ({ signal }) => client.reviewGuidance(id, signal),
    enabled: !!record && !personal && ['DRAFT', 'PENDING'].includes(record.status), refetchInterval: 5_000,
  })
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  const [blocked, setBlocked] = useState(false)
  const operation = useRef<AbortController>(null)
  const ready = record?.parseState === 'READY'
  const editable = canImport(library) && !blocked
  const canPublish = !record?.noteSubmission && library.publishMode === 'DIRECT_PUBLISH' && library.permissions?.includes('PUBLISH')
  const readyDraft = ready && record?.status === 'DRAFT'

  useEffect(() => () => operation.current?.abort(), [])

  async function act(action: 'retry' | 'submit' | 'publish') {
    if (!editable || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    const { signal } = controller
    setError('')
    setMessage('')
    setPending(true)
    try {
      const current = await client.getDocument(id, signal)
      if (current.authorId !== userId || current.libraryId !== library.id) throw new Error('资料当前不可用。')
      if (action === 'retry') {
        const currentTask = await client.processingTask(id, signal)
        if (!currentTask?.canRetry) throw new Error('当前处理任务不可重试。')
        await client.retryProcessing(currentTask.id, currentTask.version, signal)
        setMessage('已请求重新解析。')
      } else {
        if (current.parseState !== 'READY' || current.status !== 'DRAFT') throw new Error('资料状态已变化，请核对最新状态。')
        if (action === 'publish' && current.noteSubmission) throw new Error('笔记入库资料须提交独立审核。')
        await client.changeDocumentStatus(id, current.version, action, signal)
        setMessage(action === 'submit' ? '已提交审核。可在个人任务查看结果。' : '资料已发布。')
      }
    } catch (failure) {
      if (!signal.aborted) {
        setError(problem(failure))
        if (denied(failure)) setBlocked(true)
      }
    } finally {
      operation.current = null
      if (!signal.aborted) {
        await Promise.all([
          documentKey, taskKey, guidanceKey, ['documents', library.id], ['my-reviews'], ['workspace-signals'], ['libraries'],
        ].map(queryKey => cache.invalidateQueries({ queryKey })))
        setPending(false)
      }
    }
  }

  if (document.isError) return <Feedback error={problem(document.error)} retry={() => void document.refetch()} />
  if (document.isPending) return <Feedback loading="正在读取处理详情…" />
  if (!record) return <p className="empty">资料当前不可用。</p>
  return <div className="contribution-detail">
    <div className="contribution-actions">
      <span className="source-tag">{guidance.data?.reason && record.status === 'DRAFT' ? '已退回' : documentState(record)}</span>
      {record.contentRevision != null && <small>正文修订 {record.contentRevision}</small>}
      <button className="back-link" type="button" onClick={() => {
        void document.refetch()
        void task.refetch()
        if (!personal && ['DRAFT', 'PENDING'].includes(record.status)) void guidance.refetch()
      }}>刷新进度</button>
    </div>
    {task.isError ? <Feedback error={problem(task.error)} retry={() => void task.refetch()} />
      : task.isPending ? <Feedback loading="正在读取解析任务…" />
      : task.data && <>
        <small>{processingStates[task.data.state] ?? task.data.state} · 已尝试 {task.data.attempts} / {task.data.maxAttempts} 次</small>
        {task.data.errorMessage && <Feedback error={task.data.errorMessage} />}
      </>}
    {guidance.isError && !personal && ['DRAFT', 'PENDING'].includes(record.status)
      ? <Feedback error={problem(guidance.error)} retry={() => void guidance.refetch()} />
      : guidance.data && !personal && ['DRAFT', 'PENDING'].includes(record.status) && <ReviewerGuidance guidance={guidance.data} />}
    {error && <Feedback error={error} />}
    {message && <p className="updated" role="status">{message}</p>}
    <div className="contribution-actions">
      {(ready || record.status === 'PUBLISHED') && <button type="button" className="back-link" onClick={() => onRead(id)}>阅读原件</button>}
      {editable && !task.isError && task.data?.canRetry &&
        <button type="button" className="back-link" disabled={pending} onClick={() => void act('retry')}>重试解析</button>}
      {editable && readyDraft && !personal &&
        <button type="button" className="primary-button" disabled={pending} onClick={() => void act('submit')}>提交审核</button>}
      {editable && readyDraft && canPublish && personal &&
        <button type="button" className="primary-button" disabled={pending} onClick={() => void act('publish')}>发布资料</button>}
    </div>
  </div>
}

const noFilter = {}

export function ContributionHistory({ library, userId, onRead, selected, select }: {
  library: Library; userId: number; onRead: (id: number) => void; selected?: number; select: (id?: number) => void
}) {
  const documents = useQuery({
    queryKey: ['documents', library.id, noFilter],
    queryFn: ({ signal }) => client.listDocuments(library.id, noFilter, signal),
    refetchInterval: 5_000,
  })
  if (documents.isError) return <Feedback error={problem(documents.error)} retry={() => void documents.refetch()} />
  if (documents.isPending) return <Feedback loading="正在读取本人资料…" />
  const mine = documents.data.filter(item => item.authorId === userId)
  if (!mine.length) return <p className="empty">此库暂无本人创建的可访问资料。</p>
  return <div aria-label="本人资料列表">
    {mine.map(item => <article className="contribution-row" key={item.id}>
      <button type="button" className="panel-row" aria-expanded={selected === item.id} onClick={() => select(selected === item.id ? undefined : item.id)}>
        <FileText size={17} /><span className="tile-copy"><strong>{item.title}</strong><small>{item.filename}</small></span>
        <span className="source-tag">{documentState(item)}</span>
      </button>
      {selected === item.id && <ContributionDetails id={item.id} library={library} userId={userId} onRead={onRead} />}
    </article>)}
  </div>
}

export function LibraryContributions({ library, userId, onRead }: { library: Library; userId: number; onRead: (id: number) => void }) {
  const [show, setShow] = useState(false)
  const [selected, setSelected] = useState<number>()
  return <div className="library-contributions">
    <Uploads library={library} onDocument={id => { setSelected(id); setShow(true) }} />
    <section className="upload-box" aria-label="本人导入与处理">
      <button type="button" className="back-link" aria-expanded={show} onClick={() => setShow(open => !open)}>本人导入与处理</button>
      {show && <ContributionHistory library={library} userId={userId} onRead={onRead} selected={selected} select={setSelected} />}
    </section>
  </div>
}

