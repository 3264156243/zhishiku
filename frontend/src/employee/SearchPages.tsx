import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowRight, FileText, Search, SlidersHorizontal, Trash2 } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import type { Library, SearchFilters, SearchHistory, SearchInput, SearchResult } from './data/types'
import { CatalogFields } from './CatalogFields'
import { FavoriteAction } from './FavoriteAction'
import { Feedback, Modal, ScopePicker } from './WorkspaceParts'
import type { QuickSearchReturn } from './navigation'

const historyKey = ['search-history'] as const
const capsKey = ['search-capabilities'] as const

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

function SearchRows({ items, libraries, query, onRead, quick = false }: {
  items: SearchResult[]; libraries: Library[]; query: string
  onRead: (id: number, query: string) => void; quick?: boolean
}) {
  return <>{items.map(item => <div key={item.id} className={quick ? 'quick-hit' : 'search-row'}>
    <button className="panel-row search-result" type="button" data-quick-id={quick ? item.id : undefined} onClick={() => onRead(item.id, query)}>
      <FileText size={19} /><span className="tile-copy">
        <strong><Highlight text={item.title} query={query} /></strong>
        <small>{libraries.find(library => library.id === item.libraryId)?.name || '知识库资料'} · {fileFormat(item)}</small>
        {item.snippet && <span className="result-snippet"><Highlight text={item.snippet} query={query} /></span>}
      </span><ArrowRight size={16} />
    </button>
    {!quick && <FavoriteAction id={item.id} title={item.title} />}
  </div>)}</>
}

function replayInput(item: SearchHistory): SearchInput {
  const scope = item.libraryIds?.length ? item.libraryIds : item.libraryId == null ? [] : [item.libraryId]
  return { q: item.query, mode: item.mode === 'exact' ? 'exact' : 'fulltext', libraryIds: scope, page: 1 }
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
  const { data, isFetching, isError, error: searchError, refetch } = useQuery({
    queryKey: ['search-quick', query, scope, visit],
    queryFn: ({ signal }) => client.search({ q: query, page: 1, libraryIds: scope }, signal, Math.min(caps.data?.maxPageSize ?? 5, 5)),
    enabled: !!query,
  })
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

  function send() {
    if (composition.current || !valid || !term) return
    close()
    submit({ q: term, page: 1, libraryIds: scope })
  }

  return <Modal className="info-modal quick-search" title="快捷搜索" onClose={close}>
    <form className="quick-search-form search-input-row" onSubmit={event => { event.preventDefault(); send() }}>
      <input ref={field} type="search" aria-label="即时搜索关键字" value={value} placeholder="输入关键词，回车查看完整结果"
        onChange={event => { restored.current = true; setValue(event.target.value) }}
        onCompositionStart={() => { composition.current = true; setComposing(true) }}
        onCompositionEnd={() => { composition.current = false; setComposing(false) }}
        onKeyDown={event => {
          if (event.key === 'Enter' && (composition.current || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229)) event.preventDefault()
        }} />
      <button type="submit" className="primary-button" disabled={!valid || !term}><Search size={17} />完整搜索</button>
    </form>
    <div className="panel-body" ref={results}>
      {!valid ? <Feedback error={'搜索词最多 ' + limit + ' 字。'} />
        : term ? query
          ? isFetching ? <Feedback loading="正在匹配资料…" />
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
                  : item.libraryNames?.join('、') || item.libraryName || '全部可访问知识库'}</small>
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

export function SearchPanel({ libraries, input, onRead, onSearch, historyError }: {
  libraries: Library[]; input?: SearchInput; onRead: (id: number, query: string) => void
  onSearch: (input: SearchInput, remember?: boolean) => void; historyError: string
}) {
  const [draft, setDraft] = useState(input ?? empty)
  const [error, setError] = useState('')
  const composing = useRef(false)
  useEffect(() => { setDraft(input ?? empty); setError('') }, [input])
  const caps = useQuery({ queryKey: capsKey, queryFn: ({ signal }) => client.searchCapabilities(signal) })
  const authors = useQuery({
    queryKey: ['search-authors', draft.libraryIds], queryFn: ({ signal }) => client.searchAuthors(draft.libraryIds, signal),
  })
  const unavailable = !!input?.libraryIds.some(id => !libraries.some(library => library.id === id))
  const results = useQuery({
    queryKey: ['search', input],
    queryFn: ({ signal }) => client.search(input!, signal, Math.min(20, caps.data?.maxPageSize ?? 20)),
    enabled: !!input?.q && !unavailable && caps.isSuccess,
    refetchInterval: 5_000,
  })
  const data = results.isError || unavailable ? undefined : results.data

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
    const next = { ...draft, q, page: 1 }
    if (input && JSON.stringify(next) === JSON.stringify(input)) void results.refetch()
    onSearch(next, true)
  }

  function clearFilters() {
    const next = { ...empty, q: draft.q }
    setDraft(next)
    setError('')
    if (input?.q) onSearch({ ...empty, q: input.q })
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
          <label>匹配方式<select aria-label="匹配方式" value={draft.mode ?? 'fulltext'} disabled={!caps.data?.fulltext} onChange={event => patch({ mode: event.target.value as SearchInput['mode'] })}>
            <option value="fulltext">{caps.data?.fulltext === false ? '原词包含（当前检索能力）' : '全文检索'}</option>
            <option value="exact">精确包含</option>
          </select></label>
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
        : results.isError ? <Feedback error={problem(results.error)} retry={() => void results.refetch()} />
        : results.isPending ? <Feedback loading="正在搜索…" />
        : data && <>
          <p className="search-count" role="status">{data.total ? '共 ' + data.total + ' 条结果' : '未找到匹配的资料。'}</p>
          <SearchRows items={data.items} libraries={libraries} query={input.q} onRead={onRead} />
          {(data.total > data.pageSize || input.page > 1) && <div className="pager">
            <button type="button" className="back-link" disabled={input.page <= 1} onClick={() => onSearch({ ...input, page: input.page - 1 })}>上一页</button>
            <span>{input.page} / {Math.max(input.page, Math.ceil(data.total / data.pageSize))} 页</span>
            <button type="button" className="back-link" disabled={input.page * data.pageSize >= data.total} onClick={() => onSearch({ ...input, page: input.page + 1 })}>下一页</button>
          </div>}
        </>}
    </div>
  </section>
}

