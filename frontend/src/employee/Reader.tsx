import { useEffect, useMemo, useRef, useState } from 'react'
import type { ComponentType } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Check, Copy } from 'lucide-react'
import type { Components } from 'react-markdown'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { CitationLocation, DocumentSummary, Library, SourceDocument } from './data/types'
import { Feedback, Markdown } from './WorkspaceParts'
import { FavoriteAction } from './FavoriteAction'
import { extractedTextLayout, parseTextSegments } from '../reading/ExtractedText'
import type { TextSegment } from '../reading/ExtractedText'
import { documentFormat, OfficePreview, officeFormats, PreviewImage, previewHasImage, rasterFormats, slideAspectRatio } from '../reading/OriginalPreview'

export type ReadingTarget =
  | { kind: 'document'; id: number; query?: string }
  | { kind: 'citation'; id: number; conversationId: number; turnId: number; index: number }

type ReaderView = 'source' | 'text' | 'segments'

export type SourceView = ComponentType<{
  document: SourceDocument
  citation?: CitationLocation
  quote?: string
  searchTerm?: string
}>

const parseLabels: Record<string, string> = {
  FAILED: '正文解析失败。', PENDING: '正文等待解析。', PROCESSING: '正文正在解析。', QUEUED: '正文等待解析。',
}

function validLocation(document: SourceDocument, location: CitationLocation | null | undefined, segments: (TextSegment | null)[]) {
  if (!location || document.contentRevision == null || location.contentRevision !== document.contentRevision) return
  if (location.page != null && (!Number.isSafeInteger(location.page) || location.page < 1)) return
  const segment = location.kind === 'SEGMENT' && Number.isSafeInteger(location.segmentIndex) && location.segmentIndex! >= 0
    ? segments[location.segmentIndex!] : undefined
  const text = location.kind === 'BODY' && location.segmentIndex == null ? document.content : segment?.text
  if (!text || !Number.isSafeInteger(location.start) || !Number.isSafeInteger(location.end) ||
    location.start < 0 || location.end <= location.start || location.end > text.length) return
  if (segment && (location.page != null && location.page !== segment.page ||
    location.sheet != null && location.sheet !== segment.sheet ||
    location.cell != null && location.cell !== segment.cell)) return
  return location
}

function markupLocation(start: number, end: number): Components {
  function hit(node?: { position?: { start: { offset?: number }; end: { offset?: number } } }) {
    const left = node?.position?.start.offset
    const right = node?.position?.end.offset
    return left != null && right != null && left < end && right > start ? 'true' : undefined
  }
  return {
    p: ({ node, ...props }) => <p {...props} data-source-target={hit(node)} />,
    li: ({ node, ...props }) => <li {...props} data-source-target={hit(node)} />,
    tr: ({ node, ...props }) => <tr {...props} data-source-target={hit(node)} />,
    table: ({ node, ...props }) => <table {...props} data-source-target={hit(node)} />,
    pre: ({ node, ...props }) => <pre {...props} data-source-target={hit(node)} />,
    h1: ({ node, ...props }) => <h1 {...props} data-source-target={hit(node)} />,
    h2: ({ node, ...props }) => <h2 {...props} data-source-target={hit(node)} />,
    h3: ({ node, ...props }) => <h3 {...props} data-source-target={hit(node)} />,
    h4: ({ node, ...props }) => <h4 {...props} data-source-target={hit(node)} />,
    h5: ({ node, ...props }) => <h5 {...props} data-source-target={hit(node)} />,
    h6: ({ node, ...props }) => <h6 {...props} data-source-target={hit(node)} />,
  }
}

function markText(text: string, start: number, end: number) {
  return <>{text.slice(0, start)}<mark data-source-target="true">{text.slice(start, end)}</mark>{text.slice(end)}</>
}

function searchOffset(text: string, query?: string) {
  if (query) return text.toLocaleLowerCase().indexOf(query.toLocaleLowerCase())
  return -1
}

export function Reader({ target, libraries, onRead, onHidden, Source }: {
  target: ReadingTarget
  libraries: Library[]
  onRead: (document: DocumentSummary) => void
  onHidden: (target: ReadingTarget) => void
  Source?: SourceView
}) {
  const cache = useQueryClient()
  const sourceKey = target.kind === 'citation'
    ? ['source-citation', target.conversationId, target.turnId, target.index]
    : ['source-document', target.id]
  async function loadSource(signal?: AbortSignal) {
    const result = target.kind === 'citation'
      ? await client.getCitation(target.conversationId, target.turnId, target.index, signal)
      : { document: await client.getDocument(target.id, signal), location: null }
    if (result.document.id !== target.id) throw new ApiError(409, '引用对应的资料已变化，请重新打开。')
    return result
  }
  const source = useQuery({
    queryKey: sourceKey,
    queryFn: ({ signal }) => loadSource(signal),
    refetchInterval: 5_000,
  })
  const document = source.isError ? undefined : source.data?.document
  const location = source.data?.location
  const documentVersion = document?.contentRevision ?? document?.version
  const firstVersion = useRef<number | undefined>(undefined)
  if (firstVersion.current === undefined && documentVersion !== undefined) firstVersion.current = documentVersion
  const stale = documentVersion !== undefined && firstVersion.current !== documentVersion ||
    location != null && document !== undefined && location.contentRevision !== document.contentRevision
  const segments = useMemo(() => document ? parseTextSegments(document.locationsJson) : [], [document])
  const anchor = document && !stale ? validLocation(document, location, segments) : undefined
  const query = target.kind === 'document' ? target.query : undefined
  const matchedSegment = query ? segments.find(segment => segment && searchOffset(segment.text, query) >= 0) : null
  const matchedPage = matchedSegment?.page
  const initialPage = anchor?.page ?? matchedPage ?? 1
  const [selectedPage, setSelectedPage] = useState<number>()
  const [mode, setMode] = useState<ReaderView>('source')
  const [copying, setCopying] = useState(false)
  const [copyStatus, setCopyStatus] = useState('')
  const copyRequest = useRef<AbortController>(undefined)
  useEffect(() => () => copyRequest.current?.abort(), [])
  const [reopening, setReopening] = useState(false)
  const page = selectedPage ?? (Number.isSafeInteger(initialPage) && initialPage > 0 ? initialPage : 1)
  const extension = documentFormat(document?.filename ?? '')
  const office = officeFormats.has(extension)
  const graphical = (office || rasterFormats.has(extension)) && document?.contentRevision != null
  const preview = useQuery({
    queryKey: ['source-preview', target.id, document?.contentRevision, page],
    queryFn: ({ signal }) => client.preview(target.id, document!.contentRevision!, page, signal),
    enabled: !!document && !stale && graphical && mode === 'source',
    retry: (attempt, error) => attempt < 4 && error instanceof ApiError && error.status === 429,
    retryDelay: 2_000,
    refetchOnWindowFocus: false,
  })
  const previewDenied = preview.isError && denied(preview.error)
  const previewStale = preview.error instanceof ApiError && preview.error.status === 409
  const blocked = stale || previewDenied || previewStale
  const scroll = useRef<HTMLDivElement>(null)
  const recorded = useRef<string | undefined>(undefined)
  const hidden = useRef(false)

  useEffect(() => {
    const revoke = source.isError && (denied(source.error) || source.error instanceof ApiError && source.error.status === 409) ||
      blocked
    if (!revoke) hidden.current = false
    if (revoke && !hidden.current) {
      hidden.current = true
      recorded.current = undefined
      onHidden(target)
    }
  }, [source.isError, source.error, blocked, onHidden, target])

  useEffect(() => {
    if (!document || blocked) return
    const key = document.id + ':' + documentVersion
    if (recorded.current === key) return
    recorded.current = key
    onRead({
      id: document.id, title: document.title, filename: document.filename, libraryId: document.libraryId,
      status: document.status,
    })
  }, [document, documentVersion, blocked, onRead])

  const body = document?.content ?? ''
  const bodyMatch = searchOffset(body, query)
  const range = anchor?.kind === 'BODY' ? [anchor.start, anchor.end] : bodyMatch >= 0 ? [bodyMatch, bodyMatch + (query?.length ?? 0)] : undefined
  const displaySegments = segments.some(Boolean) && (anchor?.kind === 'SEGMENT' || !body)
  const hasTarget = !!(anchor || bodyMatch >= 0 || matchedSegment)
  const targetKey = (anchor?.start ?? bodyMatch) + ':' + (anchor?.segmentIndex ?? '') + ':' + documentVersion
  const plain = useMemo(() => extractedTextLayout(anchor?.kind === 'BODY' ? [] : segments, body),
    [anchor?.kind, segments, body])
  const extracted = plain.text
  const segmentOffset = anchor?.segmentIndex != null ? plain.offsets.get(anchor.segmentIndex) : undefined
  const extractedMatch = searchOffset(extracted, query)
  const textRange = anchor?.kind === 'BODY' ? [anchor.start, anchor.end]
    : segmentOffset != null && anchor ? [segmentOffset + anchor.start, segmentOffset + anchor.end]
      : extractedMatch >= 0 && query ? [extractedMatch, extractedMatch + query.length] : undefined
  const quote = anchor ? (anchor.segmentIndex == null ? body : segments[anchor.segmentIndex]?.text)?.slice(anchor.start, anchor.end) : undefined

  useEffect(() => {
    if (blocked || !hasTarget || graphical && mode === 'source') return
    const frame = requestAnimationFrame(() => scroll.current?.querySelector('[data-source-target="true"]')?.scrollIntoView({ block: 'center' }))
    return () => cancelAnimationFrame(frame)
  }, [blocked, targetKey, hasTarget, graphical, mode])

  async function copyText() {
    if (copyRequest.current || !document || !extracted) return
    const controller = new AbortController()
    copyRequest.current = controller
    setCopying(true)
    setCopyStatus('')
    try {
      const fresh = await loadSource(controller.signal)
      const version = fresh.document.contentRevision ?? fresh.document.version
      if (version !== documentVersion || fresh.location && fresh.location.contentRevision !== version) {
        void source.refetch()
        setCopyStatus('资料版本已变化，请重新打开后复制。')
        return
      }
      const parts = parseTextSegments(fresh.document.locationsJson)
      const freshAnchor = validLocation(fresh.document, fresh.location, parts)
      const { text } = extractedTextLayout(freshAnchor?.kind === 'BODY' ? [] : parts, fresh.document.content ?? '')
      controller.signal.throwIfAborted()
      if (!text) { setCopyStatus('当前没有可复制的正文。'); return }
      try {
        await navigator.clipboard.writeText(text)
        setCopyStatus('已复制正文')
      } catch {
        setMode('text')
        setCopyStatus('浏览器未允许写入剪贴板，可选择正文后手动复制。')
      }
    } catch (failure) {
      if (!aborted(failure)) {
        if (denied(failure) || failure instanceof ApiError && failure.status === 409) void source.refetch()
        setCopyStatus(problem(failure))
      }
    } finally {
      copyRequest.current = undefined
      if (!controller.signal.aborted) setCopying(false)
    }
  }

  async function reopen() {
    setReopening(true)
    try {
      const result = await source.refetch()
      if (result.isError) return
      const fresh = result.data?.document
      const version = fresh?.contentRevision ?? fresh?.version
      firstVersion.current = version
      cache.removeQueries({ queryKey: ['source-preview', target.id], type: 'inactive' })
      if (graphical && mode === 'source' && version === documentVersion) await preview.refetch()
      setSelectedPage(undefined)
    } finally {
      setReopening(false)
    }
  }

  if (reopening) return <div className="panel-body"><Feedback loading="正在重新核对资料版本与权限…" /></div>
  if (source.isError) return <div className="panel-body"><Feedback error={problem(source.error)} retry={() => void reopen()} /></div>
  if (!document) return <div className="panel-body"><Feedback loading="正在检查权限并读取资料…" /></div>
  if (blocked) return <div className="panel-body"><Feedback
    error={stale ? '资料正文版本已变化，原文已隐藏，请重新打开核对。'
      : previewStale ? '原件预览版本已变化，请重新打开。' : problem(preview.error)}
    retry={() => void reopen()} /></div>

  const parseMessage = document.parseState && document.parseState !== 'READY'
    ? parseLabels[document.parseState] ?? '正文尚不可用。' : undefined
  const previewData = preview.isError ? undefined : preview.data
  const previousPage = extension === 'xlsx' ? '上一工作表' : extension === 'pptx' ? '上一张' : '上一页'
  const nextPage = extension === 'xlsx' ? '下一工作表' : extension === 'pptx' ? '下一张' : '下一页'
  const pageUnit = extension === 'xlsx' ? '工作表' : extension === 'pptx' ? '张幻灯片' : '页'
  return <div className="reader-scroll" ref={scroll}>
    <article className="reader-paper">
      <div className="reader-meta">
        <span>{libraries.find(item => item.id === document.libraryId)?.name}</span>
        {document.contentRevision != null && <span>正文版本 V{document.contentRevision}</span>}
      </div>
      <h1>{document.title}</h1>
      <p className="updated">{document.filename}</p>
      {target.kind === 'citation' && <p className="reader-notice" role="status">{anchor
        ? <><Check size={15} />{graphical && mode === 'source' && !anchor.page ? '可在提取正文核对' : '已定位'}
          {anchor.label && ' · ' + anchor.label}
          {anchor.sheet && ' · ' + anchor.sheet}{anchor.cell && ' · ' + anchor.cell}</>
        : '此引用没有可用的精确位置，可在原文中核对。'}</p>}
      {parseMessage && <p className="reader-notice">{parseMessage}</p>}
      <div className="reader-actions" aria-label="阅读模式">
        {!!extracted && <>
          <button className="back-link" type="button" aria-pressed={mode === 'source'} onClick={() => setMode('source')}>原件</button>
          <button className="back-link" type="button" aria-pressed={mode === 'text'} onClick={() => setMode('text')}>提取正文</button>
          {segments.some(Boolean) && <button className="back-link" type="button" aria-pressed={mode === 'segments'}
            onClick={() => setMode('segments')}>分段信息</button>}
          <button className="back-link" type="button" disabled={copying} onClick={() => void copyText()}><Copy size={16} />复制正文</button>
        </>}
        {document.status === 'PUBLISHED' && <FavoriteAction id={document.id} title={document.title} />}
      </div>
      {copyStatus && <p className="updated reader-copy-status" role="status">{copyStatus}</p>}
      {mode === 'text' ? <p className="plain-source extracted-text" aria-label="连续正文">
        {textRange ? markText(extracted, textRange[0], textRange[1]) : extracted}
      </p> : Source && mode === 'source' && (!graphical || previewData) ? <Source document={document} citation={anchor} quote={quote} searchTerm={query} />
       : graphical && mode === 'source' ? <>
        {preview.isError ? <Feedback error={preview.error instanceof ApiError && preview.error.status === 429
          ? '原件预览请求较多，请稍后重试。' : problem(preview.error)} retry={() => void preview.refetch()} />
          : preview.isPending ? <Feedback loading="正在加载原件预览…" />
          : previewHasImage(previewData?.image)
            ? <PreviewImage className="source-image" alt={extension === 'pdf' ? document.title + ' · 第 ' + page + ' 页' : document.title} image={previewData.image} />
            : typeof previewData?.html === 'string'
              ? <OfficePreview className={extension === 'pptx' ? 'office-frame office-slide' : 'office-frame'}
                style={extension === 'pptx' ? { aspectRatio: slideAspectRatio(previewData.html) } : undefined}
                title={document.title + '预览'} format={extension} html={previewData.html} />
              : <p className="empty">此格式暂无可显示的原件预览。</p>}
        {office && previewData && !preview.isError && <p className="reader-preview-note">Office 基础预览，复杂版式可能有差异。</p>}
        {previewData && previewData.pages > 1 && <div className="pager">
          <button type="button" className="back-link" disabled={page <= 1} onClick={() => setSelectedPage(page - 1)}>{previousPage}</button>
          <span>{previewData.title || '第 ' + page + ' ' + pageUnit} / {previewData.pages}</span>
          <button type="button" className="back-link" disabled={page >= previewData.pages} onClick={() => setSelectedPage(page + 1)}>{nextPage}</button>
        </div>}
        {preview.isError && page !== 1 && <button type="button" className="back-link" onClick={() => setSelectedPage(1)}>返回首页</button>}
      </> : mode === 'segments' || displaySegments ? <div className="document-segments">{segments.map((segment, index) => {
        if (!segment) return null
        const offset = searchOffset(segment.text, query)
        return <section key={index}>
          {segment.label && <h2>{segment.label}</h2>}
          {mode === 'segments' && Number.isFinite(segment.confidence) && segment.confidence! >= 0 && segment.confidence! <= 1 &&
            <p className="updated">识别置信度 {Math.round(segment.confidence! * 100)}%</p>}
          <p>{anchor?.segmentIndex === index ? markText(segment.text, anchor.start, anchor.end)
            : offset >= 0 && query ? markText(segment.text, offset, offset + query.length) : segment.text}</p>
        </section>
      })}</div> : body ? <div className="document-content">
        {extension === 'md' || document.mediaType === 'text/markdown'
          ? <Markdown content={body} components={range ? markupLocation(range[0], range[1]) : undefined} />
          : <p className="plain-source">{range ? markText(body, range[0], range[1]) : body}</p>}
      </div> : <p className="empty">此资料暂无可显示的正文或原件。</p>}
    </article>
  </div>
}

