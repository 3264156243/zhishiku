import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Upload } from 'lucide-react'
import { client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Library, UploadSession } from './data/types'
import { Feedback } from './WorkspaceParts'

type Stage = 'queued' | 'hashing' | 'uploading' | 'merging' | 'paused' | 'failed' | 'done' | 'duplicate' | 'skipped'
type Job = {
  key: string
  filename: string
  stage: Stage
  file?: File
  session?: UploadSession
  progress?: { received: number; total: number }
  documentId?: number
  error?: string
}
const stageLabel: Record<Stage, string> = {
  queued: '排队中', hashing: '正在校验文件', uploading: '正在上传分片', merging: '正在合并',
  paused: '已暂停', failed: '导入失败', done: '上传完成',
  duplicate: '内容重复', skipped: '已跳过',
}
const formats = /\.(txt|md|pdf|docx|xlsx|pptx|png|jpe?g)$/i
const uploadKey = (id: number) => ['uploads', id] as const

export function canImport(library: Library) {
  return library.state === 'ACTIVE' && library.permissions?.includes('EDIT') === true
}

async function sha256(blob: Blob) {
  const digest = await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())
  return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
}

function validate(file: File) {
  if (!formats.test(file.name) || file.name.length > 255) return '请选择支持的资料格式，文件名最多 255 个字符。'
  if (!file.size || file.size > 100 * 1024 * 1024) return '单个文件须非空且不超过 100 MiB。'
}

export function Uploads({ library, onDocument }: { library: Library; onDocument: (id: number) => void }) {
  const cache = useQueryClient()
  const id = library.id
  const editable = canImport(library)
  const [expanded, setExpanded] = useState(false)
  const [jobs, setJobs] = useState<Job[]>([])
  const [blocked, setBlocked] = useState('')
  const [actionError, setActionError] = useState('')
  const [canceling, setCanceling] = useState<string>()
  const active = useRef<{ key: string; controller: AbortController }>(null)
  const cancellation = useRef<AbortController>(null)
  const filePicker = useRef<HTMLInputElement>(null)
  const selectedSession = useRef<UploadSession>(null)
  const writable = editable && !blocked
  const permitted = useRef(writable)
  const sessions = useQuery({
    queryKey: uploadKey(id), queryFn: ({ signal }) => client.listUploads(id, signal), enabled: expanded && writable,
  })

  useEffect(() => () => {
    active.current?.controller.abort()
    cancellation.current?.abort()
  }, [])
  useEffect(() => {
    permitted.current = writable
    if (!writable) active.current?.controller.abort()
  }, [writable])

  function patch(key: string, changes: Partial<Job>) {
    setJobs(items => items.map(item => item.key === key ? { ...item, ...changes } : item))
  }

  function recheckPermission(error: unknown) {
    void cache.invalidateQueries({ queryKey: ['libraries'] })
    if (!denied(error)) return
    permitted.current = false
    setBlocked(problem(error))
  }

  async function run(job: Job, file: File, signal: AbortSignal) {
    const invalid = validate(file)
    if (invalid) throw new Error(invalid)
    const identity = { filename: file.name, byteSize: file.size, sha256: await sha256(file) }
    signal.throwIfAborted()
    const session = job.session
      ? await client.getUpload(job.session.id, signal)
      : await client.beginUpload(id, identity, signal)
    patch(job.key, { session })
    if (session.libraryId !== id || session.filename !== identity.filename ||
      session.byteSize !== identity.byteSize || session.sha256 !== identity.sha256) {
      patch(job.key, { file: undefined })
      throw new Error('文件与原会话不匹配。请重新选择同名、同大小且内容相同的文件。')
    }
    if (session.state === 'COMPLETED' && session.documentId != null) return session.documentId
    if (session.state !== 'OPEN' || !(Date.parse(session.expiresAt) > Date.now())) {
      patch(job.key, { file: undefined })
      throw new Error('上传会话已过期或关闭。请重新添加文件开启新会话。')
    }
    if (!Number.isSafeInteger(session.chunkSize) || session.chunkSize < 1 ||
      session.chunkCount !== Math.ceil(file.size / session.chunkSize)) {
      throw new Error('服务器返回的分片参数有误。')
    }
    const received = new Set(session.received.filter(index => Number.isInteger(index) && index >= 0 && index < session.chunkCount))
    const updateProgress = () => patch(job.key, { progress: { received: received.size, total: session.chunkCount } })
    patch(job.key, { stage: 'uploading' })
    updateProgress()
    for (let index = 0; index < session.chunkCount; index++) {
      if (received.has(index)) continue
      const chunk = file.slice(index * session.chunkSize, (index + 1) * session.chunkSize)
      const hash = await sha256(chunk)
      signal.throwIfAborted()
      await client.putUploadChunk(session.id, index, chunk, hash, signal)
      received.add(index)
      updateProgress()
    }
    patch(job.key, { stage: 'merging' })
    return (await client.completeUpload(session.id, signal)).id
  }

  useEffect(() => {
    if (!writable || !permitted.current || active.current) return
    const job = jobs.find(item => item.stage === 'queued' && item.file)
    if (!job?.file) return
    const controller = new AbortController()
    const signal = controller.signal
    active.current = { key: job.key, controller }
    patch(job.key, { stage: 'hashing' })
    async function process(item: Job, file: File) {
      let outcome: Partial<Job>
      try {
        const documentId = await run(item, file, signal)
        signal.throwIfAborted()
        outcome = { stage: 'done', documentId, file: undefined }
        void cache.invalidateQueries({ queryKey: ['documents', id] })
        void cache.invalidateQueries({ queryKey: ['workspace-signals'] })
      } catch (error) {
        if (signal.aborted) {
          outcome = { stage: 'paused' }
        } else {
          recheckPermission(error)
          outcome = { stage: error instanceof ApiError && error.code === 'DUPLICATE_CONTENT' ? 'duplicate' : 'failed',
            error: error instanceof ApiError && error.code === 'DUPLICATE_CONTENT' ? error.message : problem(error) }
        }
      }
      active.current = null
      patch(item.key, outcome)
      void cache.invalidateQueries({ queryKey: uploadKey(id) })
    }
    void process(job, job.file)
  }, [jobs, writable])

  function queue(files: FileList | null, session?: UploadSession) {
    if (!permitted.current || !files?.length) return
    const incoming = Array.from(files, file => {
      const error = validate(file)
      return {
        key: session?.id ?? crypto.randomUUID(),
        filename: session?.filename ?? file.name, file: error ? undefined : file, session,
        stage: error ? 'failed' : 'queued', error,
      } satisfies Job
    })
    setJobs(items => [...(session ? items.filter(item => item.session?.id !== session.id) : items), ...incoming])
  }

  function pick(session?: UploadSession) {
    selectedSession.current = session ?? null
    if (!filePicker.current) return
    filePicker.current.multiple = !session
    filePicker.current.click()
  }

  function pause(job: Job) {
    if (active.current?.key === job.key) active.current.controller.abort()
    else patch(job.key, { stage: 'paused' })
  }

  async function cancel(key: string, session?: UploadSession) {
    if (!writable || cancellation.current || active.current?.key === key) return
    if (session && !window.confirm('取消此上传会话并清除服务器已接收的分片？')) return
    const controller = new AbortController()
    cancellation.current = controller
    setCanceling(key)
    setActionError('')
    try {
      if (session) await client.cancelUpload(session.id, controller.signal)
      controller.signal.throwIfAborted()
      setJobs(items => items.filter(item => item.key !== key))
      await cache.invalidateQueries({ queryKey: uploadKey(id) })
    } catch (error) {
      if (!controller.signal.aborted) {
        recheckPermission(error)
        setActionError(problem(error))
      }
    } finally {
      cancellation.current = null
      setCanceling(undefined)
    }
  }

  const remote = (sessions.isError ? [] : sessions.data ?? [])
    .filter(session => !jobs.some(job => job.session?.id === session.id))
  if (!editable && !blocked) return null

  return <section className="upload-box" aria-label="资料导入">
    {writable && <button className="back-link" type="button" aria-expanded={expanded} onClick={() => setExpanded(value => !value)}>
      <Upload size={17} />导入资料{jobs.some(job => !['done','skipped'].includes(job.stage)) && <span className="source-tag">{jobs.filter(job => !['done','skipped'].includes(job.stage)).length} 项</span>}
    </button>}
    {blocked && <Feedback error={blocked} retry={editable ? () => {
      setBlocked('')
      setJobs(items => items.map(job => job.stage === 'queued' ? { ...job, stage: 'paused' } : job))
      void cache.invalidateQueries({ queryKey: ['libraries'] })
    } : undefined} />}
    {expanded && writable && <div className="upload-body">
      <input type="file" hidden ref={filePicker} accept=".txt,.md,.pdf,.docx,.xlsx,.pptx,.png,.jpg,.jpeg"
        onChange={event => {
          queue(event.currentTarget.files, selectedSession.current ?? undefined)
          event.currentTarget.value = ''
        }} />
      <div className="contribution-actions">
        <button className="primary-button" type="button" onClick={() => pick()}>选择文件</button>
        <small>支持文档、表格、演示文稿及图片。单个文件最多 100 MiB。</small>
      </div>
      {actionError && <Feedback error={actionError} />}
      {jobs.map(job => {
        const running = active.current?.key === job.key
        const progress = job.progress ?? (job.session && { received: job.session.received.length, total: job.session.chunkCount })
        return <article className="contribution-row" key={job.key}>
          <strong>{job.filename}</strong><small role="status">{stageLabel[job.stage]}</small>
          {progress && !['done','duplicate','skipped'].includes(job.stage) && <div className="upload-progress">
            <progress aria-label={job.filename + ' 上传进度'} value={progress.received} max={progress.total} />
            <small>已上传 {progress.received} / {progress.total} 片</small>
          </div>}
          {job.error && <Feedback error={job.error} />}
          <div className="contribution-actions">
            {job.stage === 'duplicate' && <button className="back-link" type="button" disabled={!!canceling} onClick={async () => {
              if (cancellation.current) return
              const controller = new AbortController()
              cancellation.current = controller; setCanceling(job.key); setActionError('')
              try {
                if (job.session) await client.cancelUpload(job.session.id, controller.signal)
                controller.signal.throwIfAborted()
                patch(job.key, { stage: 'skipped', file: undefined, error: undefined, session: undefined })
                await cache.invalidateQueries({ queryKey: uploadKey(id) })
              } catch (error) { if (!controller.signal.aborted) { recheckPermission(error); setActionError(problem(error)) } }
              finally { cancellation.current = null; setCanceling(undefined) }
            }}>跳过</button>}
            {job.stage === 'done' && job.documentId != null && <button className="back-link" type="button" onClick={() => onDocument(job.documentId!)}>查看处理</button>}
            {(job.stage === 'queued' || job.stage === 'hashing' || job.stage === 'uploading') &&
              <button className="back-link" type="button" onClick={() => pause(job)}>暂停</button>}
            {!running && (job.stage === 'paused' || job.stage === 'failed') && !canceling && (job.file || job.session) &&
              <button className="back-link" type="button" onClick={() => {
                if (job.file) patch(job.key, { stage: 'queued', error: undefined })
                else pick(job.session)
              }}>{job.file ? '继续上传' : '选择同一文件'}</button>}
            {!running && !['done','duplicate','skipped'].includes(job.stage) && <button className="back-link" type="button" disabled={!!canceling}
              onClick={() => void cancel(job.key, job.session)}>{job.session ? '取消上传' : '移出队列'}</button>}
          </div>
        </article>
      })}
      {sessions.isError ? <Feedback error={problem(sessions.error)} retry={() => void sessions.refetch()} />
        : sessions.isPending ? <Feedback loading="正在读取未完成的上传…" />
        : !jobs.length && !remote.length ? <p className="empty">暂无导入文件。</p>
        : remote.map(session => <article className="contribution-row" key={session.id}>
          <strong>{session.filename}</strong>
          <small>已上传 {session.received.length} / {session.chunkCount} 片 · {new Date(session.expiresAt).toLocaleString('zh-CN')} 到期</small>
          <div className="contribution-actions">
            <button className="back-link" type="button" disabled={!!canceling} onClick={() => pick(session)}>选择同一文件</button>
            <button className="back-link" type="button" disabled={!!canceling} onClick={() => void cancel(session.id, session)}>取消上传</button>
          </div>
        </article>)}
    </div>}
  </section>
}

