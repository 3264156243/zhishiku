import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react'
import type { ReactNode, RefObject } from 'react'
import {
  ArrowLeft, ArrowRight, ArrowUp, ArrowUpRight, BookOpen, ChevronDown, ChevronRight, ClipboardList,
  FileText, House, LibraryBig, LoaderCircle, MessageSquare, MoreHorizontal, NotebookPen, PanelLeftClose, Plus, Star, X,
} from 'lucide-react'
import ReactMarkdown from 'react-markdown'
import type { Components } from 'react-markdown'
import remarkGfm from 'remark-gfm'
import type { Conversation, DocumentSummary, Library, Note, Turn } from './data/types'
import { pageLabel, pathFor } from './navigation'
import type { Page, View } from './navigation'
import './EvidenceTiming.css'

export function Brand() {
  return <div className="brand"><span className="brand-mark" aria-hidden="true"><i /><i /><i /></span><span>知序</span></div>
}

export function Feedback({ error, loading, retry }: { error?: string; loading?: string; retry?: () => void }) {
  if (error) return <div className="error-row" role="alert">
    <span>{error}</span>{retry && <button type="button" onClick={retry}>重试</button>}
  </div>
  if (loading) return <p className="waiting" role="status"><LoaderCircle className="spinner" size={17} />{loading}</p>
  return null
}

const sidebarPages = [
  ['home', House], ['chat', MessageSquare], ['libraries', LibraryBig], ['notes', NotebookPen],
  ['favorites', Star], ['tasks', ClipboardList],
] as const

export function Sidebar({ conversations, status, page, activeId, onNew, onSelect, onManage, onNavigate, onClose }: {
  conversations: Conversation[]
  status: ReactNode
  page: Page
  activeId: number | null
  onNew: () => void
  onSelect: (id: number) => void
  onManage: (id: number, trigger: HTMLButtonElement) => void
  onNavigate: (view: View) => void
  onClose: () => void
}) {
  return <aside className="sidebar" aria-label="工作台导航">
    <div className="sidebar-top">
      <Brand />
      <button className="icon-button" type="button" aria-label="收起会话栏" onClick={onClose}><PanelLeftClose /></button>
    </div>
    <div className="sidebar-main">
      <button className="new-chat" type="button" onClick={onNew}><Plus size={18} />新对话</button>
      <nav className="nav-links" aria-label="工作台页面">
        {sidebarPages.map(([next, Icon]) => <a key={next} href={pathFor({ page: next })}
          aria-current={page === next ? 'page' : undefined} onClick={event => {
            if (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
            event.preventDefault()
            onNavigate({ page: next })
          }}><Icon />{pageLabel(next)}</a>)}
      </nav>
      <section className="history" aria-label="会话历史">
        <h2>会话历史</h2>
        {status}
        {conversations.map(conversation => <div className="conversation-history-row" key={conversation.id}
          aria-current={activeId === conversation.id ? 'true' : undefined}>
          <button type="button" className="conversation-history-choice" title={conversation.title}
            aria-current={activeId === conversation.id ? 'true' : undefined} onClick={() => onSelect(conversation.id)}>
            <MessageSquare /><span className="conversation-history-label"><span>{conversation.title}</span>
              {(conversation.state === 'ARCHIVED' || conversation.apiManaged) && <small>{[
                conversation.state === 'ARCHIVED' ? '已归档' : '', conversation.apiManaged ? 'API 会话' : '',
              ].filter(Boolean).join(' · ')}</small>}
            </span>
          </button>
          <button type="button" className="conversation-history-more" aria-label={'会话操作：' + conversation.title}
            onClick={event => onManage(conversation.id, event.currentTarget)}><MoreHorizontal /></button>
        </div>)}
      </section>
    </div>
  </aside>
}

export function scopeLabel(ids: number[], libraries: Library[]) {
  return ids.length
    ? ids.map(id => libraries.find(item => item.id === id)?.name ?? '当前不可用的知识库').join('、')
    : '全部可访问知识库'
}

export function ScopePicker({ ids, libraries, onChange, disabled }: {
  ids: number[]; libraries: Library[]; onChange?: (ids: number[]) => void; disabled?: boolean
}) {
  const [open, setOpen] = useState(false)
  const root = useRef<HTMLDivElement>(null)
  const trigger = useRef<HTMLButtonElement>(null)
  const fullLabel = scopeLabel(ids, libraries)
  const label = ids.length > 1 ? `已选 ${ids.length} 个知识库` : fullLabel

  useEffect(() => {
    if (!open) return
    function dismiss(event: PointerEvent) {
      if (event.target instanceof Node && !root.current?.contains(event.target)) setOpen(false)
    }
    document.addEventListener('pointerdown', dismiss)
    return () => document.removeEventListener('pointerdown', dismiss)
  }, [open])

  return <div className="scope-root" ref={root} onKeyDown={event => {
    if (event.key === 'Escape' && open) {
      event.preventDefault()
      event.stopPropagation()
      setOpen(false)
      trigger.current?.focus()
    }
  }}>
    {onChange ? <>
      <button className="scope-pill" type="button" ref={trigger} aria-expanded={open && !disabled}
        disabled={disabled} title={fullLabel} onClick={() => setOpen(!open)}>
        <LibraryBig size={16} /><span>{label}</span><ChevronDown size={15} />
      </button>
      {open && !disabled && <fieldset className="scope-popup">
        <legend>知识库范围</legend>
        <button type="button" className="scope-all" aria-pressed={!ids.length} onClick={() => onChange([])}>全部可访问知识库</button>
        {libraries.map(library => <label key={library.id}>
          <input type="checkbox" checked={ids.includes(library.id)} onChange={event => {
            onChange(event.target.checked ? [...ids, library.id] : ids.filter(id => id !== library.id))
          }} />{library.name}
        </label>)}
      </fieldset>}
    </> : <span className="scope-fixed" title={fullLabel}><LibraryBig size={16} /><span>{label}</span></span>}
  </div>
}

export function Composer({ value, onChange, libraryIds, libraries, onScope, onSend, busy, blocked, home, fieldRef }: {
  value: string
  onChange: (value: string) => void
  libraryIds: number[]
  libraries: Library[]
  onScope?: (ids: number[]) => void
  onSend: () => void
  busy: boolean
  blocked: boolean
  home: boolean
  fieldRef: RefObject<HTMLTextAreaElement | null>
}) {
  const composing = useRef(false)
  useLayoutEffect(() => {
    const node = fieldRef.current
    if (!node) return
    node.style.height = 'auto'
    node.style.height = `${node.scrollHeight}px`
  }, [value, fieldRef])

  function send() {
    if (value.trim() && !busy && !blocked && !composing.current) onSend()
  }

  return <form className={home ? 'composer composer-home' : 'composer'} onSubmit={event => {
    event.preventDefault()
    send()
  }}>
    <textarea ref={fieldRef}
      rows={1} aria-label={home ? '输入问题' : '继续追问'}
      placeholder={home ? '输入问题，查找你有权限访问的资料…' : '继续追问…'}
      value={value} onChange={event => onChange(event.target.value)}
      onCompositionStart={() => { composing.current = true }}
      onCompositionEnd={() => { composing.current = false }}
      onKeyDown={event => {
        if (event.key !== 'Enter' || event.shiftKey || composing.current ||
          event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return
        event.preventDefault()
        send()
      }}
    />
    <div className="composer-bar">
      <ScopePicker ids={libraryIds} libraries={libraries} onChange={onScope} disabled={busy} />
      <div className="send-controls">
        {!home && <span className="keyboard-hint">Enter 发送 · Shift+Enter 换行</span>}
        <button className="send-button" type="submit" aria-label="发送问题" disabled={!value.trim() || busy || blocked}>
          {busy ? <LoaderCircle className="spinner" size={19} /> : <ArrowUp size={21} strokeWidth={2.2} />}
        </button>
      </div>
    </div>
  </form>
}

export function Home({ libraries, librariesStatus, notesStatus, recent, note, composer, onLibraries, onLibrary, onReading, onNote, assistant }: {
  libraries: Library[]
  librariesStatus: ReactNode
  notesStatus: ReactNode
  recent?: DocumentSummary
  note?: Note
  composer: ReactNode
  onLibraries: () => void
  onLibrary: (id: number) => void
  onReading: () => void
  onNote: (id: number) => void
  assistant?: boolean
}) {
  return <div className="home-content">
    <section className="hero" aria-labelledby="home-title">
      <div className="hero-intro">
        <div className="blueprint" aria-hidden="true"><i /><i /><i /><i /></div>
        <div className="hero-copy">
          <h1 id="home-title">{assistant ? '开始新对话' : '今天想了解什么？'}</h1>
          <p>向工作知识库提问，打开引用即可核对原文。</p>
        </div>
      </div>
      {composer}
    </section>
    {!assistant && <div className="home-shelf">
      <section className="shelf-card">
        <div className="shelf-heading"><h2><LibraryBig />我的知识库</h2><button type="button" className="icon-button" aria-label="查看全部知识库" onClick={onLibraries}><ArrowUpRight /></button></div>
        {librariesStatus}
        {libraries.slice(0, 4).map((library, index) => <button key={library.id} type="button" className="library-tile" onClick={() => onLibrary(library.id)}>
          <span className={`file-icon ${['blue', 'teal', 'amber'][index % 3]}`}><BookOpen size={16} /></span>
          <span className="tile-copy"><strong>{library.name}</strong><small>{library.state === 'ARCHIVED'
            ? '已归档' : library.description || '查看资料'}</small></span>
          <ChevronRight size={15} className="tile-arrow" />
        </button>)}
      </section>
      <div className="shelf-secondary">
        <section className="shelf-card">
          <div className="shelf-heading"><h2><BookOpen />继续阅读</h2></div>
          {recent ? <button type="button" className="library-tile feature-tile" onClick={onReading}>
            <span className="file-icon blue"><FileText size={18} /></span>
            <span className="tile-copy"><strong>{recent.title}</strong><small>{libraries.find(item => item.id === recent.libraryId)?.name}</small></span>
            <ArrowRight size={17} className="tile-arrow" />
          </button> : <p className="empty">打开资料后可从这里继续阅读。</p>}
        </section>
        <section className="shelf-card">
          <div className="shelf-heading"><h2><NotebookPen />最近笔记</h2></div>
          {notesStatus}
          {note && <button type="button" className="library-tile feature-tile" onClick={() => onNote(note.id)}>
            <span className="file-icon amber"><NotebookPen size={17} /></span>
            <span className="tile-copy"><strong>{note.title}</strong>{note.updatedAt && <small>{note.updatedAt.slice(0, 10)}</small>}</span>
            <ArrowRight size={17} className="tile-arrow" />
          </button>}
        </section>
      </div>
    </div>}
  </div>
}

export function Question({ text }: { text: string }) {
  return <div className="question"><p>{text}</p></div>
}

export function Markdown({ content, components }: { content: string; components?: Components }) {
  return <ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml components={{
    a: ({ children }) => <span>{children}</span>,
    img: ({ alt }) => alt ? <span>{alt}</span> : null,
    ...components,
  }}>{content}</ReactMarkdown>
}

export function AnswerCard({ turn, onCitation }: { turn: Turn; onCitation: (index: number) => void }) {
  const isFile = turn.strategy === 'assistant-find-document-v1'
  const general = turn.strategy === 'assistant-general-v1'
  const simulated = turn.engine === 'mock-v1'
  const evidence = turn.evidence.map((item, index) => ({ item, index })).filter(({ item }) => !item.unavailable && item.documentId != null)
  const groundedTemplate = ['BUILTIN', 'PUBLISHED'].includes(turn.prompt?.source ?? '')
  const grounded = !isFile && !general && !simulated && evidence.length > 0 && groundedTemplate
  const unavailable = ['UNAVAILABLE', 'PARTIALLY_UNAVAILABLE'].includes(turn.evidenceAssessment?.state ?? '')
  const conversational = ['knowledge-greeting-v1', 'assistant-clarify-v1', 'assistant-assistance-v1', 'assistant-out-of-scope-v1'].includes(turn.strategy)
  // The assessment describes retrieval, while evidence contains the citations selected for the answer.
  const groundedRefusal = groundedTemplate && !simulated && turn.evidence.length === 0
  const insufficient = !conversational && (turn.evidenceAssessment?.state === 'NO_EVIDENCE' || groundedRefusal)
  const source = general ? 'AI 通用知识' : unavailable ? '部分资料不可用' : grounded ? '知识库资料'
    : isFile && evidence.length ? '文件查找' : insufficient ? '资料不足' : ''

  return <div className="answer">
    <span className="brand-mark answer-mark" aria-hidden="true"><i /><i /><i /></span>
    <div className="answer-content">
      <div className="answer-header">
        <strong>知序助手</strong>
        {source && <span className={`source-tag ${general ? 'assistant-general-v1' : unavailable || source === '资料不足' ? 'insufficient-demo' : ''}`}>{source}</span>}
        {simulated && <span className="source-tag insufficient-demo">模拟模型</span>}
      </div>
      <div className="answer-body"><Markdown content={turn.answer} /></div>
      {!general && evidence.map(({ item, index }) => <button key={index} className="citation" type="button" onClick={() => onCitation(index)}>
        <span className="file-icon blue"><FileText size={17} /></span>
        <span className="tile-copy"><strong>{item.title || '打开原文'}</strong><small>{isFile ? '打开文件' : item.location?.label || '核对原文'}</small></span>
        <ArrowUpRight className="tile-arrow" size={19} />
      </button>)}
      {!general && evidence.some(({ item }) => item.timing) && <details className="evidence-timing">
        <summary>引用时效</summary>
        <p>本轮引用的时间快照；元数据更新时间不代表制度效力或签发时间。</p>
        <ul>{evidence.filter(({ item }) => item.timing).map(({ item, index }) => <li key={index}>
          <strong>{item.title}</strong>
          <span>生效：{item.timing!.effectiveFrom ? <time dateTime={item.timing!.effectiveFrom}>{new Date(item.timing!.effectiveFrom).toLocaleString('zh-CN')}</time> : '未设定'}
            {' · '}到期：{item.timing!.expiresAt ? <time dateTime={item.timing!.expiresAt}>{new Date(item.timing!.expiresAt).toLocaleString('zh-CN')}</time> : '未设定'}</span>
          <span>检索：<time dateTime={item.timing!.retrievedAt}>{new Date(item.timing!.retrievedAt).toLocaleString('zh-CN')}</time></span>
          {item.timing!.metadataUpdatedAt && <span>元数据更新：<time dateTime={item.timing!.metadataUpdatedAt}>{new Date(item.timing!.metadataUpdatedAt).toLocaleString('zh-CN')}</time></span>}
        </li>)}</ul>
      </details>}
    </div>
  </div>
}

export function Modal({ className = '', title, onClose, children }: {
  className?: string
  title: string
  onClose: () => void
  children: ReactNode
}) {
  const ref = useRef<HTMLDialogElement>(null)
  const titleId = useId()
  useLayoutEffect(() => {
    const dialog = ref.current
    if (!dialog) return
    dialog.showModal()
    return () => dialog.close()
  }, [])
  return <dialog ref={ref} aria-labelledby={titleId} className={`modal ${className}`}
    onCancel={event => { event.preventDefault(); onClose() }}
    onClick={event => { if (event.target === event.currentTarget) onClose() }}>
    <div className="modal-inner">
      <div className="modal-header">
        <h2 id={titleId}>{title}</h2>
        {className === 'reader'
          ? <button className="back-link" type="button" autoFocus onClick={onClose} aria-label="返回来源"><ArrowLeft size={17} />返回</button>
          : <button className="icon-button" type="button" autoFocus onClick={onClose} aria-label="关闭"><X /></button>}
      </div>
      {children}
    </div>
  </dialog>
}

