import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { App as AntApp, ConfigProvider, theme } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import { Copy } from 'lucide-react'
import SourceViewer from '../components/SourceViewer'
import DocumentComments from '../components/DocumentComments'
import { ApiError as SharedApiError } from '../api'
import { extractedTextLayout, parseTextSegments } from '../reading/ExtractedText'
import '../components/NoteMarkdownEditor.css'
import '../reading/SharedReader.css'
import { aborted, client, denied, problem, workspaceApi } from './data/api'
import { ApiError } from './data/protocol'
import type { CitationLocation, DocumentSummary, Library, SourceDocument } from './data/types'
import { Feedback } from './WorkspaceParts'
import { FavoriteAction } from './FavoriteAction'

export type ReadingTarget =
  | { kind: 'document'; id: number; query?: string; commentId?: number }
  | { kind: 'citation'; id: number; conversationId: number; turnId: number; index: number }

function validLocation(document: SourceDocument, location?: CitationLocation | null) {
  if (!location || location.contentRevision !== document.contentRevision) return
  if (location.page != null && (!Number.isSafeInteger(location.page) || location.page < 1)) return
  const segments = parseTextSegments(document.locationsJson)
  const segment = location.kind === 'SEGMENT' && Number.isSafeInteger(location.segmentIndex) && location.segmentIndex! >= 0
    ? segments[location.segmentIndex!] : undefined
  const text = location.kind === 'BODY' && location.segmentIndex == null ? document.content : segment?.text
  if (!text || !Number.isSafeInteger(location.start) || !Number.isSafeInteger(location.end) ||
      location.start < 0 || location.end <= location.start || location.end > text.length) return
  if (segment && (location.page != null && location.page !== segment.page || location.sheet != null && location.sheet !== segment.sheet ||
      location.cell != null && location.cell !== segment.cell)) return
  return location
}

async function commentRequest<T>(route: string, options: RequestInit): Promise<T> {
  try { return await workspaceApi<T>(route, options) }
  catch (error) {
    if (error instanceof ApiError) throw new SharedApiError(error.status, error.message, error.code)
    throw error
  }
}

export function Reader({ target, libraries, onRead, onHidden, dark = false }: {
  target: ReadingTarget; libraries: Library[]; onRead: (document: DocumentSummary) => void
  onHidden: (target: ReadingTarget) => void; dark?: boolean
}) {
  const firstVersion = useRef<number>(undefined)
  const copyRequest = useRef<AbortController>(undefined)
  const [blocked, setBlocked] = useState('')
  const [copying, setCopying] = useState(false)
  const [copyStatus, setCopyStatus] = useState('')
  const [reopening, setReopening] = useState(false)
  const [commentTarget, setCommentTarget] = useState(target.kind === 'document' ? target.commentId : undefined)
  const [panelHost, setPanelHost] = useState<HTMLDivElement | null>(null)
  const hidden = useRef(false)
  const recorded = useRef<string>(undefined)
  async function loadSource(signal?: AbortSignal) {
    const value = target.kind === 'citation'
      ? await client.getCitation(target.conversationId, target.turnId, target.index, signal)
      : { document: await client.getDocument(target.id, signal), location: null }
    if (value.document.id !== target.id) throw new ApiError(409, '引用对应的资料已变化，请重新打开。')
    return value
  }
  const source = useQuery({
    queryKey: target.kind === 'citation' ? ['source-citation', target.conversationId, target.turnId, target.index] : ['source-document', target.id],
    queryFn: ({ signal }) => loadSource(signal), refetchInterval: 5_000, retry: false, gcTime: 0,
  })
  const document = source.isError ? undefined : source.data?.document
  const version = document?.contentRevision ?? document?.version
  if (firstVersion.current === undefined && version !== undefined) firstVersion.current = version
  const stale = version !== undefined && firstVersion.current !== version ||
    source.data?.location != null && source.data.location.contentRevision !== document?.contentRevision
  const citation = document && !stale ? validLocation(document, source.data?.location) : undefined
  const segments = useMemo(() => parseTextSegments(document?.locationsJson), [document?.locationsJson])
  const text = extractedTextLayout(segments, document?.content ?? '').text
  const query = target.kind === 'document' ? target.query : undefined
  const quote = citation ? (citation.kind === 'BODY' ? document?.content : segments[citation.segmentIndex!]?.text)?.slice(citation.start, citation.end) : undefined
  const matchedPage = query ? segments.find(segment => segment?.text.toLocaleLowerCase().includes(query.toLocaleLowerCase()))?.page : undefined
  const preview = useCallback(async (page: number, signal: AbortSignal) => {
    try { return await client.preview(target.id, version!, page, signal) }
    catch (error) {
      if (error instanceof ApiError) throw new SharedApiError(error.status, error.message, error.code)
      throw error
    }
  }, [target.id, version])
  useEffect(() => () => copyRequest.current?.abort(), [])
  useEffect(() => {
    if (!source.isError && !stale && !blocked) { hidden.current = false; return }
    if (hidden.current) return
    hidden.current = true
    recorded.current = undefined
    onHidden(target)
  }, [source.isError, stale, blocked, onHidden, target])
  useEffect(() => {
    if (!document || stale || blocked || recorded.current === `${document.id}:${version}`) return
    recorded.current = `${document.id}:${version}`
    onRead(document)
  }, [document, version, stale, blocked, onRead])
  async function copy() {
    if (copyRequest.current || !document || !text) return
    const controller = new AbortController(); copyRequest.current = controller; setCopying(true); setCopyStatus('')
    try {
      const fresh = await loadSource(controller.signal)
      if ((fresh.document.contentRevision ?? fresh.document.version) !== version ||
          fresh.location && fresh.location.contentRevision !== version) throw new ApiError(409, '资料版本已变化，请重新打开后复制。')
      const value = extractedTextLayout(parseTextSegments(fresh.document.locationsJson), fresh.document.content ?? '').text
      controller.signal.throwIfAborted()
      try { await navigator.clipboard.writeText(value); setCopyStatus('已复制正文') }
      catch { setCopyStatus('浏览器未允许写入剪贴板，可切换提取文字后手动复制。') }
    } catch (error) {
      if (!aborted(error)) {
        if (denied(error) || error instanceof ApiError && [401, 409].includes(error.status)) setBlocked(problem(error))
        setCopyStatus(problem(error))
      }
    } finally { copyRequest.current = undefined; if (!controller.signal.aborted) setCopying(false) }
  }
  async function reopen() {
    setReopening(true)
    try {
      const fresh = await source.refetch()
      if (!fresh.isError && fresh.data) { firstVersion.current = fresh.data.document.contentRevision ?? fresh.data.document.version; setBlocked(''); setCopyStatus('') }
    } finally { setReopening(false) }
  }
  if (reopening) return <Feedback loading="正在重新核对资料版本与权限…" />
  if (source.isError) return <Feedback error={problem(source.error)} retry={() => void reopen()} />
  if (!document) return <Feedback loading="正在检查权限并读取资料…" />
  if (stale || blocked) return <Feedback error={blocked || '资料正文版本已变化，原文已隐藏，请重新打开核对。'} retry={() => void reopen()} />
  const annotation = quote && citation ? { quote, contentRevision: citation.contentRevision, page: citation.page ?? undefined, requestId: 0 } : undefined
  return <ConfigProvider locale={zhCN} getPopupContainer={trigger => trigger?.closest<HTMLElement>('.shared-document-reader') ?? window.document.body}
    theme={{ algorithm: dark ? theme.darkAlgorithm : theme.defaultAlgorithm, token: { colorPrimary: dark ? '#a4bfff' : '#244cb3', colorBgContainer: dark ? '#182438' : '#fff', colorBgElevated: dark ? '#213149' : '#fff', colorText: dark ? '#e5ecf9' : '#1b2841', colorBorder: dark ? '#324867' : '#dce3ef', borderRadius: 7, fontFamily: '"Segoe UI", "Microsoft YaHei", sans-serif' } }}>
    <AntApp className="shared-document-reader">
      <div ref={setPanelHost} className="workspace-reader-panel-host" />
      <header className="shared-reader-header">
        <div className="shared-reader-title"><h1>{document.title}</h1><p>{document.filename} · V{version} · {libraries.find(library => library.id === document.libraryId)?.name}</p></div>
        <div className="shared-reader-actions">{!!text && <button type="button" className="back-link" disabled={copying} onClick={() => void copy()}><Copy size={16} />复制正文</button>}
          {document.status === 'PUBLISHED' && <FavoriteAction id={document.id} title={document.title} />}
          {panelHost && document.status === 'PUBLISHED' && document.parseState === 'READY' &&
            <DocumentComments documentId={document.id} target={commentTarget}
              canWrite={libraries.some(library => library.id === document.libraryId && library.state === 'ACTIVE')}
              request={commentRequest} container={panelHost} onClose={() => setCommentTarget(undefined)} />}</div>
      </header>
      {citation && <p className="reader-notice" role="status">引用位置：{citation.label}{citation.sheet ? ` · ${citation.sheet}` : ''}{citation.cell ? ` · ${citation.cell}` : ''}</p>}
      {copyStatus && <p className="reader-notice" role="status">{copyStatus}</p>}
      <SourceViewer key={`${document.id}:${version}`} document={document} mode="workspace" citation={citation} annotation={annotation}
        initialPage={citation?.page ?? matchedPage} match={query ? { term: query, mode: 'exact' } : undefined}
        previewRequest={preview} onCopy={copy} onPreviewError={error => {
          if (error instanceof SharedApiError && [401, 403, 404, 409].includes(error.status)) setBlocked(error.message)
        }} />
    </AntApp>
  </ConfigProvider>
}
