import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowRight, FileText, Search, SlidersHorizontal, Trash2 } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import type { Library, SearchFilters, SearchHistory, SearchInput, SearchMode, SearchPage, SearchResult } from './data/types'
import { CatalogFields } from './CatalogFields'
import { FavoriteAction } from './FavoriteAction'
import { Feedback, Modal, ScopePicker } from './WorkspaceParts'
import type { QuickSearchReturn } from './navigation'

const historyKey = ['search-history'] as const
const capsKey = ['search-capabilities'] as const

function useResultVerification(data: SearchPage | undefined, libraries: number[], snapshot: string, enabled: boolean) {
  const [invalid, setInvalid] = useState<{ snapshot: string; message: string }>()
  const verification = useQuery({
    queryKey: ['search-verification', snapshot],
    queryFn: ({ signal }) => client.verifySearch(data?.resolvedLibraries ?? libraries,
      Object.fromEntries((data?.items ?? []).map(item => [String(item.id), item.version])), signal).then(() => true),
    enabled: enabled && !!data && invalid?.snapshot !== snapshot,
    refetchInterval: 5_000, retry: false, refetchOnWindowFocus: true,
  })
  useEffect(() => {
    if (verification.isError) setInvalid({ snapshot, message: problem(verification.error) })
  }, [verification.isError, verification.error, snapshot])
  return verification.isError ? problem(verification.error) : invalid?.snapshot === snapshot ? invalid.message : ''
}

export function useSearchHistoryWrite() {
  const cache = useQueryClient()
  const [error, setError] = useState('')
  async function remember(input: SearchInput) {
    setError('')
    try {
      await client.rememberSearch(input)
      await cache.invalidateQueries({ queryKey: historyKey })
    } catch (failure) {
      if (!aborted(failure)) setError('搜索历史保存失败。' + problem(failure))
    }
  }
  return { remember, error }
}

export function Highlight({ text, query }: { text: string; query: string }) {
  const words = [...new Set(query.trim().split(/\s+/).filter(Boolean))].sort((a, b) => b.length - a.length)
  if (!words.length) return text
  const re = new RegExp('(' + words.map(word => word.replace(/[.*+?^$\x7b\x7d()|[\]\\]/g, '\\$&')).join('|') + ')', 'giu')
  return <>{text.split(re).map((item, index) => index % 2 ? <mark key={index}>{item}</mark> : item)}</>
}

function fileFormat(item: SearchResult) {
  return (item.fileType || item.filename.split('.').at(-1) || '').toUpperCase()
}

function SearchRows({ items, libraries, query, onRead, quick = false, matches, semantic = false }: {
  items: SearchResult[]; libraries: Library[]; query: string
  onRead: (id: number, query: string) => void; quick?: boolean
  matches?: SearchPage['matches']; semantic?: boolean
}) {
  return <>{items.map(item => {
    const meaningMatch = matches?.[item.id] === 'SEMANTIC' || semantic && !matches?.[item.id]
    return <div key={item.id} className={quick ? 'quick-hit' : 'search-row'}>
    <button className="panel-row search-result" type="button" data-quick-id={quick ? item.id : undefined} onClick={() => onRead(item.id, meaningMatch ? item.snippet?.trim() || '' : query)}>
      <FileText size={19} /><span className="tile-copy">
        <strong><Highlight text={item.title} query={query} /></strong>
        <small>{libraries.find(library => library.id === item.libraryId)?.name || '知识库资料'} · {fileFormat(item)}</small>
        {item.snippet && <span className="result-snippet">{meaningMatch ? item.snippet : <Highlight text={item.snippet} query={query} />}</span>}
      </span><ArrowRight size={16} />
    </button>
    {!quick && <FavoriteAction id={item.id} title={item.title} />}
  </div>})}</>
}

const modes: Record<SearchMode, string> = { fulltext: '全文检索', exact: '精确包含', semantic: '语义检索', hybrid: '混合检索' }

function replayInput(item: SearchHistory): SearchInput {
  const scope = item.libraryIds?.length ? item.libraryIds : item.libraryId == null ? [] : [item.libraryId]
  const mode = Object.hasOwn(modes, item.mode) ? item.mode as SearchMode : 'fulltext'
  return { q: item.query, mode, libraryIds: scope, page: 1, rerank: false, statisticsRequestId: crypto.randomUUID() }
}

export function QuickSearch({ restore, close, browse, submit, onRead, libraries, scope }: {
  restore?: QuickSearchReturn; close: () => void; browse: () => void; submit: (input: SearchInput) => void
  onRead: (context: QuickSearchReturn) => void; libraries: Library[]; scope: number[]
}) {
  const [value, setValue] = useState(restore?.query ?? '')
  const [settled, setSettled] = useState(restore?.query ?? '')
  const [visit] = useState(() => crypto.randomUUID())
  const [composing, setComposing] = useState(false)
  const composition = useRef(false)
  const field = useRef<HTMLInputElement>(null)
  const results = useRef<HTMLDivElement>(null)
  const restored = useRef(false)
  const cache = useQueryClient()
  const [removing, setRemoving] = useState(false)
  const [error, setError] = useState('')
  const term = value.trim()
  const caps = useQuery({ queryKey: capsKey, queryFn: ({ signal }) => client.searchCapabilities(signal) })
  const limit = caps.data?.maxQueryCodePoints ?? 256
  const valid = [...term].length <= limit

  useEffect(() => { field.current?.focus() }, [])

  useEffect(() => {
    if (composing || !valid || !term) return
    const timer = setTimeout(() => setSettled(term), 330)
    return () => clearTimeout(timer)
  }, [term, valid, composing])

  const query = settled && settled === term && !composing && valid ? settled : ''
  const { data, dataUpdatedAt, isFetching, isError, error: searchError, refetch } = useQuery({
    queryKey: ['search-quick', query, scope, visit],
    queryFn: ({ signal }) => client.quickSearch(query, scope, signal),
    enabled: !!query, retry: false, refetchOnWindowFocus: false,
  })
  const suggestions = useQuery({
    queryKey: ['search-suggestions', query, scope, visit],
    queryFn: ({ signal }) => client.searchSuggestions(query, scope, signal),
    enabled: !!query, retry: false, refetchInterval: 5_000, refetchOnWindowFocus: false,
  })
  const invalidResults = useResultVerification(data, scope.length ? scope : libraries.map(item => item.id),
    'quick:' + visit + ':' + query + ':' + JSON.stringify(scope) + ':' + dataUpdatedAt, !!query && !isFetching && !isError)
  useLayoutEffect(() => {
    if (!restore || restored.current || query !== restore.query || !data || isFetching || isError) return
    restored.current = true
    const panel = results.current
    if (panel) panel.scrollTop = restore.scrollTop
    const result = panel?.querySelector<HTMLButtonElement>(`[data-quick-id="${restore.documentId}"]`)
    const focus = result ?? field.current
    focus?.focus({ preventScroll: true })
  }, [restore, query, data, isFetching, isError])
  const history = useQuery({
    queryKey: historyKey, queryFn: ({ signal }) => client.searchHistory(signal), enabled: !term,
  })
  const recent = history.isError ? [] : history.data ?? []

  async function remove(id?: number) {
    if (removing || id == null && !window.confirm('清空此账号的搜索历史？')) return
    setRemoving(true)
    setError('')
    try {
      await client.removeSearchHistory(id)
      await cache.invalidateQueries({ queryKey: historyKey })
    } catch (failure) { if (!aborted(failure)) setError(problem(failure)) }
    finally { setRemoving(false) }
  }

  function send(suggested?: string) {
    if (composition.current || !valid || !term) return
    close()
    submit({ q: suggested ?? term, page: 1, libraryIds: scope, mode: 'fulltext', statisticsRequestId: crypto.randomUUID() })
  }

  return <Modal className="info-modal quick-search" title="快捷搜索" onClose={close}>
    <form className="quick-search-form search-input-row" onSubmit={event => { event.preventDefault(); send() }}>
      <input ref={field} type="search" aria-label="即时搜索关键字" value={value} placeholder="输入关键词，回车查看完整结果"
        onChange={event => { restored.current = true; setValue(event.target.value) }}
        onCompositionStart={() => { composition.current = true; setComposing(true) }}
        onCompositionEnd={() => { composition.current = false; setComposing(false) }}
        onKeyDown={event => {
          if (event.key === 'Enter' && (composition.current || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)) event.preventDefault()
          if (event.key === 'ArrowDown' && !composition.current) {
            const first = results.current?.querySelector<HTMLButtonElement>('[data-search-suggestion]')
            if (first) { event.preventDefault(); first.focus() }
          }
        }} />
      <button type="submit" className="primary-button" disabled={!valid || !term}><Search size={17} />完整搜索</button>
    </form>
    <div className="panel-body" ref={results}>
      {!!query && valid && !composing && !isError && !invalidResults && <section className="quick-suggestions" aria-label="标题搜索建议" onKeyDown={event => {
        if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return
        const buttons = Array.from(event.currentTarget.querySelectorAll<HTMLButtonElement>('[data-search-suggestion]'))
        if (!buttons.length) return
        const current = buttons.indexOf(document.activeElement as HTMLButtonElement)
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? buttons.length - 1
          : event.key === 'ArrowDown' ? (current + 1) % buttons.length : (current + buttons.length - 1) % buttons.length
        event.preventDefault(); buttons[next]?.focus()
      }}>
        {suggestions.isError ? <Feedback error={problem(suggestions.error)} retry={() => void suggestions.refetch()} />
          : suggestions.isPending ? <p className="search-count">正在查找标题建议…</p>
          : suggestions.data?.length ? suggestions.data.map((item, index) => <button type="button" className="panel-row"
            data-search-suggestion key={item.query + index} aria-label={'建议搜索：' + item.query} onClick={() => send(item.query)}>
            <Search size={16} /><span className="tile-copy"><strong>{item.query}</strong>
              <small>{item.kind === 'SIMILAR_TITLE' ? '近似标题' : '标题匹配'}</small></span><ArrowRight size={15} />
          </button>) : <p className="search-count">暂无标题匹配，按回车搜索正文</p>}
      </section>}
      {!valid ? <Feedback error={'搜索词最多 ' + limit + ' 字。'} />
        : term ? query
          ? invalidResults ? <Feedback error={'资料或权限已变化，已隐藏旧结果。' + invalidResults} retry={() => void refetch()} />
            : isFetching ? <Feedback loading="正在匹配资料…" />
            : isError ? <Feedback error={problem(searchError)} retry={() => void refetch()} />
              : data?.items.length ? <SearchRows items={data.items} libraries={libraries} query={query} onRead={(documentId, q) => {
                const context = { query: q, scope, documentId, scrollTop: results.current?.scrollTop ?? 0 }
                close()
                onRead(context)
              }} quick />
                : <p className="empty">本次没有匹配的资料。</p>
          : !composing && <Feedback loading="正在匹配资料…" />
        : <>
          <div className="quick-history-heading"><h3>近期搜索</h3>
            {recent.length > 0 && <button type="button" className="back-link" disabled={removing} onClick={() => void remove()}>清空历史</button>}</div>
          {error && <Feedback error={error} />}
          {history.isError ? <Feedback error={problem(history.error)} retry={() => void history.refetch()} />
            : history.isPending ? <Feedback loading="正在读取搜索历史…" />
            : !recent.length ? <p className="empty">暂无搜索记录。</p>
            : recent.slice(0, 12).map(item => <div key={item.id} className="search-history-row">
              <button type="button" className="panel-row" disabled={item.scopeUnavailable} onClick={() => {
                close()
                submit(replayInput(item))
              }}><Search size={16} /><span className="tile-copy">
                <strong>{item.query}</strong>
                <small>{item.scopeUnavailable ? '原搜索范围当前不可用'
                  : item.libraryNames?.join('、') || item.libraryName || '全部可访问知识库'} · {modes[item.mode as SearchMode] ?? modes.fulltext}</small>
              </span></button>
              <button type="button" className="icon-button" aria-label={'删除搜索记录 ' + item.query}
                disabled={removing} onClick={() => void remove(item.id)}><Trash2 size={16} /></button>
            </div>)}
          <button className="back-link" type="button" onClick={() => { close(); browse() }}>打开搜索页面<ArrowRight size={15} /></button>
        </>}
    </div>
  </Modal>
}

const empty: SearchInput = { q: '', libraryIds: [], page: 1 }
const fileTypes = ['txt', 'md', 'pdf', 'docx', 'xlsx', 'pptx', 'png', 'jpg', 'jpeg']
const fallbackReasons: Record<string, string> = {
  EMPTY_SCOPE: '当前没有可检索的知识库', HISTORY_MODE: '历史资料使用关键词查询',
  SCOPE_NOT_APPROVED: '所选知识库尚未启用向量检索', CANDIDATE_LIMIT: '候选资料超出语义检索处理范围',
  NO_CURRENT_INDEX: '尚无可用的当前向量索引', PARTIAL_INDEX: '部分资料的向量索引缺失或需要更新',
  INDEX_CAPACITY: '索引块数超出本次处理范围', VECTOR_UNAVAILABLE: '向量服务当前不可用',
}
const rerankReasons: Record<string, string> = {
  NOT_CONFIGURED: '尚未配置独立重排模型，保留原排序', BASELINE_FALLBACK: '已回退至关键词结果，保留原排序',
  SORT_OVERRIDE: '已按更新时间排序，未进行重排', EMPTY: '没有可重排的结果',
  CANDIDATE_LIMIT: '完整候选集合超过重排上限，保留原排序', SCOPE_NOT_APPROVED: '所选范围尚未获准重排，保留原排序',
  TEXT_BUDGET: '候选原文超过重排处理范围，保留原排序', BUSY: '重排服务繁忙，保留原排序',
  TIMEOUT: '重排超时，保留原排序', INTERRUPTED: '重排已中断，保留原排序',
  MODEL_UNAVAILABLE: '重排服务不可用，保留原排序', MALFORMED_RESPONSE: '重排返回格式异常，保留原排序',
}

function SearchExecution({ data, input }: { data: SearchPage; input: SearchInput }) {
  const requested = data.requestedMode ?? input.mode ?? 'fulltext'
  const effective = data.effectiveMode ?? requested
  return <aside className="search-execution" aria-label="检索执行情况" data-search-execution>
    <p>{modes[requested]}{requested !== effective ? ' → ' + modes[effective] : ''}
      {data.fallbackReason && ' · ' + (fallbackReasons[data.fallbackReason] ?? '本次已调整检索方式')}
      {data.rerank?.requested && ' · ' + (data.rerank.applied ? '已完成独立重排' : rerankReasons[data.rerank.reason] ?? '未应用独立重排，保留原排序')}</p>
    <details><summary>检索信息</summary>
      <p>请求方式：{modes[requested]}；实际方式：{modes[effective]}。语义及混合排序分数不代表置信度。</p>
      {data.fallbackReason && <p>降级原因：{data.fallbackReason}</p>}
      <p>向量请求：{data.vectorAttempted ? '已尝试' : '未发起'}{data.model ? ' · ' + data.model : ''}</p>
      {data.rerank && <p>独立重排：{data.rerank.applied ? '已应用' : data.rerank.attempted ? '已尝试，未应用' : '未调用'} · {data.rerank.reason}
        {data.rerank.model ? ' · ' + data.rerank.model : ''}</p>}
      <p>检索引擎：{data.engine}{data.strategy ? ' · ' + data.strategy : ''}</p>
    </details>
  </aside>
}

export function SearchPanel({ libraries, input, onRead, onSearch, historyError }: {
  libraries: Library[]; input?: SearchInput; onRead: (id: number, query: string) => void
  onSearch: (input: SearchInput, remember?: boolean) => void; historyError: string
}) {
  const [draft, setDraft] = useState(input ?? empty)
  const [error, setError] = useState('')
  const composing = useRef(false)
  const requestKeys = useRef(new Map<string, string>())
  useEffect(() => { setDraft(input ?? empty); setError('') }, [input])
  const caps = useQuery({ queryKey: capsKey, queryFn: ({ signal }) => client.searchCapabilities(signal) })
  const authors = useQuery({
    queryKey: ['search-authors', draft.libraryIds], queryFn: ({ signal }) => client.searchAuthors(draft.libraryIds, signal),
  })
  const unavailable = !!input?.libraryIds.some(id => !libraries.some(library => library.id === id))
  const intent = JSON.stringify(input && { ...input, page: 1, statisticsRequestId: undefined })
  if (!requestKeys.current.has(intent)) requestKeys.current.set(intent, crypto.randomUUID())
  const statisticsRequestId = input?.statisticsRequestId ?? requestKeys.current.get(intent)!
  const results = useQuery({
    queryKey: ['search', input, statisticsRequestId],
    queryFn: ({ signal }) => client.search({ ...input!, statisticsRequestId }, signal, Math.min(20, caps.data?.maxPageSize ?? 20)),
    enabled: !!input?.q && !unavailable && caps.isSuccess,
    retry: false, staleTime: Infinity, refetchOnMount: false, refetchOnWindowFocus: false, refetchOnReconnect: false,
  })
  const invalidResults = useResultVerification(results.data, input?.libraryIds.length ? input.libraryIds : libraries.map(item => item.id),
    'search:' + JSON.stringify(input) + ':' + statisticsRequestId + ':' + results.dataUpdatedAt,
    !!input?.q && !unavailable && results.isSuccess && !results.isFetching)
  const data = results.isError || unavailable || invalidResults || results.isFetching ? undefined : results.data

  function patch(next: Partial<SearchInput>) {
    setDraft(value => ({ ...value, ...next }))
    setError('')
  }

  function apply() {
    const q = draft.q.trim()
    if (!q || composing.current) return
    const limit = caps.data?.maxQueryCodePoints ?? 256
    if ([...q].length > limit) return setError('搜索词最多 ' + limit + ' 字。')
    if (draft.from && draft.until && draft.from > draft.until) return setError('开始日期应早于或等于结束日期。')
    const next = { ...draft, q, page: 1, statisticsRequestId: crypto.randomUUID() }
    onSearch(next, true)
  }

  function clearFilters() {
    const next = { ...empty, q: draft.q }
    setDraft(next)
    setError('')
    if (input?.q) onSearch({ ...empty, q: input.q, statisticsRequestId: crypto.randomUUID() })
  }

  return <section className="search-panel">
    <form className="search-form" onSubmit={event => { event.preventDefault(); apply() }}>
      <div className="search-input-row">
        <input type="search" value={draft.q} aria-label="搜索关键字" placeholder="输入资料名称或正文关键字" required
          onCompositionStart={() => { composing.current = true }} onCompositionEnd={() => { composing.current = false }}
          onKeyDown={event => {
            if (event.key === 'Enter' && (composing.current || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)) event.preventDefault()
          }}
          onChange={event => patch({ q: event.target.value })} />
        <button className="primary-button" type="submit" disabled={!draft.q.trim()}><Search size={17} />搜索</button>
      </div>
      <div className="search-tools">
        <ScopePicker ids={draft.libraryIds} libraries={libraries} onChange={ids => patch({
          libraryIds: ids, folderId: undefined, tagId: undefined, authorId: undefined,
        })} />
        <label className="search-mode">匹配方式<select aria-label="匹配方式" value={draft.mode ?? 'fulltext'} onChange={event => patch({
          mode: event.target.value as SearchMode, rerank: false,
        })}>{Object.entries(modes).map(([value, label]) => <option key={value} value={value}>
            {value === 'fulltext' && caps.data?.fulltext === false ? '全文检索（原词包含）' : label}
          </option>)}</select></label>
        <button type="button" className="back-link" onClick={clearFilters}>清除筛选</button>
      </div>
      <details className="search-filter">
        <summary><SlidersHorizontal size={16} />筛选条件</summary>
        <div className="filters-grid">
          <label>文件格式<select aria-label="文件格式" value={draft.fileType ?? ''} onChange={event => patch({ fileType: event.target.value || undefined })}>
            <option value="">所有格式</option>{fileTypes.map(type => <option value={type} key={type}>{type.toUpperCase()}</option>)}
          </select></label>
          <label>上传人<select aria-label="上传人" value={draft.authorId ?? ''} disabled={authors.isPending || authors.isError} onChange={event =>
            patch({ authorId: event.target.value ? Number(event.target.value) : undefined })}>
            <option value="">所有上传人</option>
            {draft.authorId && (authors.isError || !authors.data?.some(author => author.id === draft.authorId)) && <option value={draft.authorId}>所选上传人</option>}
            {!authors.isError && authors.data?.map(author => <option value={author.id} key={author.id}>{author.displayName}</option>)}
          </select></label>
          <label>更新日期从<input type="date" value={draft.from ?? ''} onChange={event => patch({ from: event.target.value || undefined })} /></label>
          <label>更新日期至<input type="date" value={draft.until ?? ''} onChange={event => patch({ until: event.target.value || undefined })} /></label>
          <label>排序<select aria-label="排序" value={draft.sort ?? 'relevance'} onChange={event => patch({ sort: event.target.value as SearchFilters['sort'] })}>
            <option value="relevance">相关度</option><option value="updated-desc">最近更新</option><option value="updated-asc">最早更新</option>
          </select></label>
          {(draft.mode === 'semantic' || draft.mode === 'hybrid') && <label className="search-rerank">
            <input type="checkbox" checked={draft.rerank ?? false} onChange={event => patch({ rerank: event.target.checked })} />
            启用独立重排（可用时）<small>默认关闭；未配置服务时保留原排序。</small></label>}
          {draft.libraryIds.length === 1 && <CatalogFields key={draft.libraryIds[0]} libraryId={draft.libraryIds[0]}
            filter={{ folderId: draft.folderId, tagId: draft.tagId }} change={patch} />}
        </div>
        {authors.isError && <Feedback error={problem(authors.error)} retry={() => void authors.refetch()} />}
      </details>
      {error && <Feedback error={error} />}
      {historyError && <Feedback error={historyError} />}
    </form>
    <div className="panel-body search-results">
      {caps.isError ? <Feedback error={problem(caps.error)} retry={() => void caps.refetch()} />
        : unavailable ? <p className="empty">原搜索范围当前不可用，可清除筛选或选择其他范围。</p>
        : !input?.q ? <p className="empty">输入关键字搜索有权限阅读的资料。</p>
        : invalidResults ? <Feedback error={'资料或权限已变化，已隐藏旧结果。' + invalidResults} retry={() => void results.refetch()} />
        : results.isError ? <Feedback error={problem(results.error)} retry={() => void results.refetch()} />
        : results.isPending || results.isFetching ? <Feedback loading="正在搜索…" />
        : data && <>
          <SearchExecution data={data} input={input} />
          <p className="search-count" role="status">{data.total ? '共 ' + data.total + ' 条结果' : '未找到匹配的资料。'}</p>
          <SearchRows items={data.items} libraries={libraries} query={input.q} onRead={onRead} matches={data.matches} semantic={data.effectiveMode === 'semantic'} />
          {(data.total > data.pageSize || input.page > 1) && <div className="pager">
            <button type="button" className="back-link" disabled={input.page <= 1} onClick={() => onSearch({ ...input, page: input.page - 1 })}>上一页</button>
            <span>{input.page} / {Math.max(input.page, Math.ceil(data.total / data.pageSize))} 页</span>
            <button type="button" className="back-link" disabled={input.page * data.pageSize >= data.total} onClick={() => onSearch({ ...input, page: input.page + 1 })}>下一页</button>
          </div>}
        </>}
    </div>
  </section>
}

