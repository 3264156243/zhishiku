import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowLeft, ArrowUpRight, BookOpen, ChevronDown, LogOut, Menu, Moon, PanelLeftOpen, Search, Sun } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import { refreshAccess } from './data/access'
import { detailKey, generationsKey, activeGeneration, useGenerations } from './data/generations'
import { ApiError, canReadLibrary, normalizeQuestion } from './data/protocol'
import type { ConversationDetail, DocumentSummary, Favorite, SearchInput, SearchPage, User, WorkspaceSignals } from './data/types'
import { LibraryPanel, librariesKey } from './Panels'
import { NotesPanel, notesKey } from './NotesPage'
import { Reader } from './Reader'
import type { ReadingTarget } from './Reader'
import { AnswerCard, Composer, Feedback, Home, Modal, Question, scopeLabel, Sidebar } from './WorkspaceParts'
import { FavoritesPage, Notifications, RoutePage, TasksPage, signalsKey } from './PersonalPages'
import { favoritesKey, useFavorites } from './FavoriteAction'
import { QuickSearch, SearchPanel, useSearchHistoryWrite } from './SearchPages'
import { pageLabel, useWorkspaceNavigation } from './navigation'
import { AnswerFeedback } from './AnswerFeedback'
import { AnswerNote } from './AnswerNote'
import { ConversationActions } from './ConversationActions'
import type { QuickSearchReturn, View } from './navigation'

function adminLink(config?: string) {
  if (!config) return
  try {
    const url = new URL(config, window.location.href)
    if (['http:', 'https:'].includes(url.protocol) && !url.username && !url.password) return url.href
  } catch {
    return undefined
  }
}

const generationLabels: Record<string, string> = {
  PREPARING: '正在准备问题…', GENERATING: '正在生成回答…', VALIDATING: '正在核对回答…',
  CHECKING: '正在从服务器确认结果…', CANCEL_REQUESTED: '正在停止生成…',
}

function dataStatus(isError: boolean, isPending: boolean, error: unknown, refetch: () => void,
  count: number, loading: string, empty: string): ReactNode {
  if (isError) return <Feedback error={problem(error)} retry={refetch} />
  if (isPending) return <Feedback loading={loading} />
  return count ? null : <p className="empty">{empty}</p>
}

function invalidAccess(error: unknown) {
  return error instanceof ApiError && [401, 403, 404, 409].includes(error.status)
}

export function Workspace({ user, logout, logoutBusy, logoutError, adminUrl, dark, toggleTheme }: {
  user: User
  logout: () => Promise<void>
  logoutBusy: boolean
  logoutError: string
  adminUrl?: string
  dark: boolean
  toggleTheme: () => void
}) {
  const cache = useQueryClient()
  useFavorites(true)
  const noteUnsaved = useRef(false)
  const noteDraftRecoverable = useRef(false)
  const managementUnsaved = useRef(false)
  const managementBusy = useRef(false)
  const commentUnsaved = useRef(false)
  function confirmCommentLeave() {
    return !commentUnsaved.current || window.confirm('评论尚未发表，确定离开阅读器？')
  }
  function allowLeave(signingOut = false) {
    if (managementBusy.current) return false
    if (!confirmCommentLeave()) return false
    if (managementUnsaved.current && !window.confirm('会话名称尚未保存，确定放弃修改并离开？')) return false
    return !noteUnsaved.current || window.confirm(signingOut
      ? '笔记有尚未同步的变更，退出会清除草稿。确定退出？'
      : noteDraftRecoverable.current
        ? '笔记有未同步的草稿，可在同一标签页返回后恢复。确定离开？'
        : '笔记有未保存或尚未确认的变更。确定离开？')
  }
  const nav = useWorkspaceNavigation(user.id, allowLeave)
  useEffect(() => {
    function commentDraft(event: Event) {
      const detail = (event as CustomEvent<{ source: string; dirty: boolean }>).detail
      if (detail?.source === 'comments') commentUnsaved.current = detail.dirty
    }
    window.addEventListener('knowledge-reader-dirty', commentDraft)
    return () => window.removeEventListener('knowledge-reader-dirty', commentDraft)
  }, [])
  const { view, reader } = nav
  const activeId = view.page === 'chat' ? view.id ?? null : null
  const [drafts, setDrafts] = useState<Record<number, string>>({})
  const [scope, setScope] = useState<number[]>([])
  const [recent, setRecent] = useState<DocumentSummary>()
  const [drawerOpen, setDrawerOpen] = useState(false)
  const [sidebarOpen, setSidebarOpen] = useState(true)
  const [accountOpen, setAccountOpen] = useState(false)
  const [quick, setQuick] = useState<{ restore?: QuickSearchReturn }>()
  const [managedConversation, setManagedConversation] = useState<number>()
  const managementTrigger = useRef<HTMLButtonElement>(undefined)
  const searchHistory = useSearchHistoryWrite()
  const [creating, setCreating] = useState(false)
  const [errors, setErrors] = useState<Record<number, string>>({})
  const [stopping, setStopping] = useState(false)
  const [stopMessages, setStopMessages] = useState<Record<number, string>>({})
  const area = useRef<HTMLDivElement>(null)
  const content = useRef<HTMLDivElement>(null)
  const field = useRef<HTMLTextAreaElement>(null)
  const account = useRef<HTMLDivElement>(null)
  const accountTrigger = useRef<HTMLButtonElement>(null)
  const sidebarTrigger = useRef<HTMLButtonElement>(null)
  const positions = useRef(new Map<string, number>())
  const restoring = useRef(false)
  const previouslyReading = useRef<ReadingTarget>(undefined)
  const lastAccessChange = useRef<string>(undefined)
  const lastLibraryGrants = useRef<string>(undefined)
  const stick = useRef(false)
  const createLock = useRef(false)
  const stopLock = useRef(false)
  const generationSeen = useRef<{ id: number; active: boolean }>(undefined)

  const libraryQuery = useQuery({
    queryKey: librariesKey,
    queryFn: ({ signal }) => client.listLibraries(signal),
    refetchInterval: 15_000,
  })
  const noteQuery = useQuery({
    queryKey: notesKey,
    queryFn: ({ signal }) => client.listNotes(signal),
    refetchInterval: view.page === 'notes' ? 10_000 : false,
  })
  const conversationList = useQuery({ queryKey: ['conversations'], queryFn: ({ signal }) => client.listConversations(signal), refetchInterval: 10_000 })
  const signalQuery = useQuery({
    queryKey: signalsKey, queryFn: ({ signal }) => client.workspaceSignals(signal), refetchInterval: 10_000,
    refetchOnReconnect: 'always', retry: false,
  })
  const detailQuery = useQuery({
    queryKey: detailKey(activeId ?? 0),
    queryFn: ({ signal }) => client.getConversation(activeId!, signal),
    enabled: activeId != null,
    refetchInterval: 5_000,
  })
  const { attempts, send: generate, recheck, clearIfSaved, discard } = useGenerations()
  const draftKey = activeId ?? 0
  const attempt = activeId != null ? attempts[activeId] : undefined
  const detail = detailQuery.isError ? undefined : detailQuery.data
  const conversation = detail?.conversation
  // Keep transiently hidden UI mounted so a failed poll cannot discard an unsaved feedback draft.
  // Confirmed loss of access discards this subtree instead of retaining sensitive state.
  const retainedDetail = detailQuery.isError && invalidAccess(detailQuery.error) || libraryQuery.isError && invalidAccess(libraryQuery.error)
    ? undefined : detailQuery.data
  const retainedConversation = retainedDetail?.conversation
  const conversationVerified = !detailQuery.isError && !libraryQuery.isError
  const observer = useQuery({
    queryKey: generationsKey(activeId ?? 0),
    queryFn: ({ signal }) => client.generations(activeId!, signal),
    enabled: activeId != null && !!conversation,
    refetchInterval: query => query.state.data?.some(activeGeneration) || attempt ? 1_000 : 5_000,
  })
  const observed = observer.isError ? undefined : observer.data
  const activeRecord = observed?.find(activeGeneration)
  const turns = detail?.turns ?? []
  const libraries = libraryQuery.isError ? [] : libraryQuery.data?.filter(canReadLibrary) ?? []
  const notes = noteQuery.isError ? [] : noteQuery.data?.filter(note => !note.restricted) ?? []
  const conversations = conversationList.isError ? [] : conversationList.data ?? []
  const activeScope = conversation ? conversation.scopeLibraries ?? [conversation.libraryId] : scope
  const readOnly = !!conversation && (conversation.state !== 'ACTIVE' || conversation.apiManaged || turns.length >= 50)
  const selectedScopeUnavailable = scope.some(id => !libraries.some(library => library.id === id))
  const draft = drafts[draftKey] ?? ''
  const authenticatedAdminUrl = user.systemRole === 'ADMIN' ? adminLink(adminUrl) : undefined
  const signals = signalQuery.isError ? undefined : signalQuery.data
  const accessChanges = signals?.items.filter(item => item.kind === 'ACCESS_RESULT').map(item => item.key).sort().join(',')
  const libraryGrants = !libraryQuery.isError && libraryQuery.data?.map(library =>
    [library.id, library.state, library.memberRole, [...library.permissions ?? []].sort().join(',')].join(':')).sort().join('|')
  const signalError = signalQuery.isError ? problem(signalQuery.error) : undefined
  const busy = creating || !!attempt && attempt.phase !== 'UNRESOLVED'
  const homeReady = !libraryQuery.isPending && !libraryQuery.isError && !selectedScopeUnavailable

  const librariesStatus = dataStatus(libraryQuery.isError, libraryQuery.isPending, libraryQuery.error, () => void libraryQuery.refetch(),
    libraries.length, '正在读取知识库…', '暂无可访问的知识库。')
  const notesStatus = dataStatus(noteQuery.isError, noteQuery.isPending, noteQuery.error, () => void noteQuery.refetch(),
    notes.length, '正在读取笔记…', '暂无笔记。')
  const conversationStatus = dataStatus(conversationList.isError, conversationList.isPending, conversationList.error,
    () => void conversationList.refetch(), conversations.length, '正在读取会话历史…', '开始提问后，对话会显示在这里。')

  useEffect(() => {
    if (accessChanges == null) return
    if (lastAccessChange.current != null && lastAccessChange.current !== accessChanges) void refreshAccess(cache)
    lastAccessChange.current = accessChanges
  }, [accessChanges, cache])

  useEffect(() => {
    if (typeof libraryGrants !== 'string') return
    if (lastLibraryGrants.current != null && lastLibraryGrants.current !== libraryGrants) void refreshAccess(cache)
    lastLibraryGrants.current = libraryGrants
  }, [libraryGrants, cache])

  useEffect(() => {
    if (!accountOpen) return
    function dismiss(event: PointerEvent) {
      if (event.target instanceof Node && !account.current?.contains(event.target)) setAccountOpen(false)
    }
    window.addEventListener('pointerdown', dismiss)
    return () => window.removeEventListener('pointerdown', dismiss)
  }, [accountOpen])

  useEffect(() => {
    const desktop = window.matchMedia('(min-width: 761px)')
    function closeDrawerOnDesktop() {
      if (desktop.matches) setDrawerOpen(false)
    }
    desktop.addEventListener('change', closeDrawerOnDesktop)
    return () => desktop.removeEventListener('change', closeDrawerOnDesktop)
  }, [])

  useEffect(() => {
    if (activeId == null || !observed) return
    if (detail) clearIfSaved(activeId, detail, observed)
    if (generationSeen.current?.id === activeId && generationSeen.current.active && !activeRecord) {
      void cache.invalidateQueries({ queryKey: detailKey(activeId) })
      void cache.invalidateQueries({ queryKey: ['conversations'] })
    }
    generationSeen.current = { id: activeId, active: !!activeRecord }
  }, [activeId, observed, detail, activeRecord])

  useLayoutEffect(() => {
    const scroller = area.current
    if (!scroller || !content.current) return
    const top = positions.current.get(nav.key) ?? 0
    stick.current = false
    restoring.current = top > 0
    scroller.scrollTop = top
    const resize = new ResizeObserver(() => {
      if (!restoring.current) return
      scroller.scrollTop = top
      if (scroller.scrollTop >= top - 1) restoring.current = false
    })
    resize.observe(content.current)
    return () => resize.disconnect()
  }, [nav.key])

  useLayoutEffect(() => {
    if (stick.current && !reader && area.current && activeId != null) {
      area.current.scrollTop = area.current.scrollHeight
    }
  }, [activeId, turns.length, attempt, reader])

  function rememberScroll() {
    if (!area.current || restoring.current) return
    const { scrollTop, scrollHeight, clientHeight } = area.current
    positions.current.set(nav.key, scrollTop)
    if (!reader) stick.current = scrollHeight - clientHeight - scrollTop < 60
  }

  function navigate(next: View) {
    rememberScroll()
    stick.current = false
    setAccountOpen(false)
    setDrawerOpen(false)
    nav.go(next)
  }

  function openReader(target: ReadingTarget, context?: QuickSearchReturn) {
    rememberScroll()
    nav.open(target, context)
  }

  function changeDraft(value: string) {
    setDrafts(previous => ({ ...previous, [draftKey]: value }))
    if (errors[draftKey]) setErrors(previous => ({ ...previous, [draftKey]: '' }))
  }

  async function send() {
    if (createLock.current || busy || readOnly || activeRecord || attempt ||
      (activeId == null ? !homeReady : !conversation || !conversationVerified)) return
    let question: string
    try {
      question = normalizeQuestion(draft)
    } catch (error) {
      setErrors(previous => ({ ...previous, [draftKey]: problem(error) }))
      return
    }

    const original = activeId
    const origin = nav.key
    createLock.current = true
    try {
      let serverConversation = conversation
      if (!serverConversation) {
        setCreating(true)
        const chars = Array.from(question)
        const title = chars.length > 100 ? chars.slice(0, 99).join('') + '…' : question
        serverConversation = await client.createConversation(title, scope)
        cache.setQueryData(detailKey(serverConversation.id), { conversation: serverConversation, turns: [] })
        void cache.invalidateQueries({ queryKey: ['conversations'] })
        setScope([])
        if (nav.currentKey() === origin) navigate({ page: 'chat', id: serverConversation.id })
      }
      setDrafts(previous => previous[draftKey] === draft ? { ...previous, [draftKey]: '' } : previous)
      setErrors(previous => ({ ...previous, [draftKey]: '' }))
      const id = serverConversation.id
      setStopMessages(previous => ({ ...previous, [id]: '' }))
      if (activeId === id && nav.currentKey() === origin) stick.current = true
      void generate(id, { question, version: serverConversation.version, requestId: crypto.randomUUID() })
    } catch (error) {
      if (!aborted(error)) {
        if (original === null) void cache.invalidateQueries({ queryKey: ['conversations'] })
        setErrors(previous => ({ ...previous, [draftKey]: problem(error) }))
      }
    } finally {
      setCreating(false)
      createLock.current = false
    }
  }

  async function stop() {
    if (activeId == null || !activeRecord || stopLock.current) return
    stopLock.current = true
    setStopping(true)
    try {
      const result = await client.cancel(activeId, activeRecord.requestKey)
      setStopMessages(previous => ({ ...previous, [activeId]:
        result.state === 'SUCCEEDED' ? '本次生成已经完成，回答已保存。'
          : result.state === 'CANCELLED' ? '服务端已停止本次生成。' : '已提交停止请求，正在等待服务端确认。' }))
      void cache.invalidateQueries({ queryKey: detailKey(activeId) })
      void cache.invalidateQueries({ queryKey: generationsKey(activeId) })
    } catch (error) {
      if (!aborted(error)) setStopMessages(previous => ({ ...previous, [activeId]: problem(error) }))
    } finally {
      setStopping(false)
    }
  }

  useLayoutEffect(() => { setQuick(undefined); setManagedConversation(undefined) }, [nav.key, reader])

  useLayoutEffect(() => {
    const previous = previouslyReading.current
    previouslyReading.current = reader
    if (!previous || reader) return
    if (nav.quickReturn) setQuick({ restore: nav.quickReturn })
    if (view.page === 'libraries' && view.id != null) void cache.invalidateQueries({ queryKey: ['documents', view.id] })
    if (view.page === 'search') void cache.invalidateQueries({ queryKey: ['search-verification'] })
    if (view.page === 'tasks') void cache.invalidateQueries({ queryKey: ['my-reviews'] })
    if (view.page === 'notes' && view.id != null) void cache.invalidateQueries({ queryKey: ['note-submissions', view.id] })
    void cache.invalidateQueries({ queryKey: ['contribution-document', previous.id] })
    if (view.page === 'favorites') void cache.invalidateQueries({ queryKey: favoritesKey })
    if (previous.kind === 'citation' && activeId === previous.conversationId) {
      stick.current = false
      requestAnimationFrame(() => field.current?.focus({ preventScroll: true }))
    }
  }, [reader, view.page, view.id])

  async function hideDocument(target: ReadingTarget) {
    setRecent(previous => previous?.id === target.id ? undefined : previous)
    const keys = [['documents'], ['search'], ['search-quick'], ['search-suggestions'], ['search-verification'], ['conversation'], ['my-reviews'],
      ['note-submissions'], ['note'], notesKey, favoritesKey, signalsKey]
    await Promise.all(keys.map(queryKey => cache.cancelQueries({ queryKey })))
    cache.setQueriesData<DocumentSummary[]>({ queryKey: ['documents'] }, previous => previous?.filter(item => item.id !== target.id))
    cache.setQueryData<Favorite[]>(favoritesKey, previous => previous?.filter(item => item.documentId !== target.id))
    cache.setQueryData<WorkspaceSignals>(signalsKey, previous => previous && ({
      ...previous, items: previous.items.filter(item => item.documentId !== target.id),
    }))
    cache.setQueriesData<SearchPage>({ predicate: query => ['search', 'search-quick'].includes(String(query.queryKey[0])) }, previous => {
      if (!previous) return
      const items = previous.items.filter(item => item.id !== target.id)
      return { ...previous, items, total: Math.max(0, previous.total - (previous.items.length - items.length)) }
    })
    cache.setQueriesData<ConversationDetail>({ queryKey: ['conversation'] }, previous => previous && ({
      ...previous,
      turns: previous.turns.map(turn => {
        const citationTurn = target.kind === 'citation' && previous.conversation.id === target.conversationId && turn.id === target.turnId
        if (!citationTurn && !turn.evidence.some(item => item.documentId === target.id)) return turn
        return {
          ...turn,
          answer: '原回答引用的资料当前不可用，回答内容已隐藏。',
          evidenceAssessment: { state: 'UNAVAILABLE' },
          evidence: turn.evidence.map((item, index) => item.documentId === target.id || citationTurn && index === target.index
            ? { unavailable: true, documentId: null, title: null, location: null } : item),
        }
      }),
    }))
    void Promise.all([...keys, ['libraries']].map(queryKey => cache.invalidateQueries({
      queryKey, refetchType: queryKey[0] === 'search' ? 'none' : 'active',
    })))
  }

  const sidebar = {
    conversations, status: conversationStatus, activeId, page: view.page,
    onNew: () => navigate({ page: 'home' }),
    onSelect: (id: number) => navigate({ page: 'chat', id }),
    onManage: (id: number, trigger: HTMLButtonElement) => {
      managementTrigger.current = trigger
      setDrawerOpen(false)
      setManagedConversation(id)
    },
    onNavigate: navigate,
  }

  function closeManagement() {
    setManagedConversation(undefined)
    requestAnimationFrame(() => {
      if (managementTrigger.current?.isConnected) managementTrigger.current.focus()
      else document.querySelector<HTMLButtonElement>('button[aria-label="打开会话历史"]')?.focus()
    })
  }

  function deletedConversation(id: number) {
    managementBusy.current = false
    managementUnsaved.current = false
    discard(id)
    setDrafts(previous => { const next = { ...previous }; delete next[id]; return next })
    setErrors(previous => { const next = { ...previous }; delete next[id]; return next })
    setStopMessages(previous => { const next = { ...previous }; delete next[id]; return next })
    closeManagement()
    if (activeId === id) navigate({ page: 'home' })
  }

  function submitSearch(input: SearchInput, remember = false) {
    if (view.page !== 'search' || JSON.stringify(nav.search) !== JSON.stringify(input)) {
      rememberScroll()
      if (!nav.go({ page: 'search' }, { search: input })) return
    }
    if (remember) void searchHistory.remember(input)
  }

  const composer = <>
    {errors[draftKey] && <Feedback error={errors[draftKey]} />}
    {activeId == null && selectedScopeUnavailable && !libraryQuery.isError &&
      <p className="error-row" role="status">已选的知识库当前不可用，请重新选择范围。</p>}
    <Composer value={draft} onChange={changeDraft} fieldRef={field} libraryIds={activeScope} libraries={libraries}
      onScope={activeId == null ? setScope : undefined} onSend={() => void send()} busy={busy}
      blocked={activeId == null ? libraryQuery.isPending || libraryQuery.isError || selectedScopeUnavailable : !conversationVerified || !!attempt || !!activeRecord}
      home={activeId == null} />
  </>

  return <div className="app">
    {sidebarOpen && <div className="desktop-sidebar"><Sidebar {...sidebar} onClose={() => {
      setSidebarOpen(false)
      requestAnimationFrame(() => sidebarTrigger.current?.focus())
    }} /></div>}
    <div className="workspace">
      <header className="topbar">
        <div className="topbar-start">
          <button ref={sidebarTrigger} type="button" className="icon-button desktop-reveal" hidden={sidebarOpen}
            aria-label="展开会话栏" onClick={() => setSidebarOpen(true)}><PanelLeftOpen /></button>
          <button type="button" className="icon-button mobile-reveal" aria-label="打开会话历史" onClick={() => setDrawerOpen(true)}><Menu /></button>
          <span className="topbar-title">{pageLabel(view.page)}</span>
        </div>
        <div className="topbar-actions">
          <button type="button" className="search-button" aria-label="企业搜索" aria-expanded={!!quick} onClick={() => setQuick({})}>
            <Search size={17} /><span>搜索</span>
          </button>
          <Notifications signals={signals} error={signalError} retry={() => void signalQuery.refetch()}
            adminUrl={authenticatedAdminUrl} read={(id, commentId) => openReader({ kind: 'document', id, commentId })}
            openTask={task => { rememberScroll(); nav.go({ page: 'tasks' }, { task }) }} />
          <button type="button" className="icon-button" aria-label={dark ? '切换到浅色主题' : '切换到深色主题'}
            onClick={toggleTheme}>{dark ? <Sun /> : <Moon />}</button>
          <div className="account" ref={account} onKeyDown={event => {
            if (event.key === 'Escape' && accountOpen) {
              setAccountOpen(false)
              accountTrigger.current?.focus()
            }
          }}>
            <button type="button" ref={accountTrigger} className="account-trigger"
              aria-label={'账号菜单，' + (user.displayName || user.username)} aria-expanded={accountOpen} onClick={() => setAccountOpen(!accountOpen)}>
              <span className="avatar" aria-hidden="true">{Array.from(user.displayName || user.username)[0]}</span>
              <span className="account-name">{user.displayName || user.username}</span><ChevronDown size={15} />
            </button>
            {accountOpen && <div className="account-popover">
              <p>{user.displayName || user.username} · {user.systemRole === 'ADMIN' ? '系统管理员' : '员工'}</p>
              {authenticatedAdminUrl && <a className="account-link menu-divider" href={authenticatedAdminUrl}>进入管理后台<ArrowUpRight size={17} /></a>}
              <button type="button" className="menu-divider" disabled={logoutBusy} onClick={() => { if (allowLeave(true)) void logout() }}>
                {logoutBusy ? '正在退出…' : '退出登录'}<LogOut size={16} />
              </button>
              {logoutError && <Feedback error={logoutError} />}
            </div>}
          </div>
        </div>
      </header>
      <main className="main-workspace">
        <div ref={area} className="main-scroll" onScroll={rememberScroll} aria-label={activeId != null ? '对话内容' : pageLabel(view.page)} tabIndex={0}
          onWheel={() => { restoring.current = false }} onTouchStart={() => { restoring.current = false }}
          onKeyDown={() => { restoring.current = false }}>
          <div ref={content} className="route-content">
          {(view.page === 'home' || view.page === 'chat' && activeId == null) &&
            <Home libraries={libraries} librariesStatus={librariesStatus} notesStatus={notesStatus}
            recent={recent && libraries.some(library => library.id === recent.libraryId) ? recent : undefined} note={notes[0]} composer={composer}
            onLibraries={() => navigate({ page: 'libraries' })} onLibrary={id => navigate({ page: 'libraries', id })}
            onReading={() => { if (recent) openReader({ kind: 'document', id: recent.id }) }}
            onNote={id => navigate({ page: 'notes', id })} assistant={view.page === 'chat'} />}
          {activeId != null && <div className="conversation">
              {detailQuery.isError && <Feedback error={problem(detailQuery.error)} retry={() => void detailQuery.refetch()} />}
              {!detailQuery.isError && libraryQuery.isError && <Feedback error="知识库权限暂不可核验，已隐藏会话内容。" retry={() => void libraryQuery.refetch()} />}
              {!retainedConversation ? !detailQuery.isError && !libraryQuery.isError && <Feedback loading="正在读取会话…" /> : <div hidden={!conversationVerified}>
                <div className="conversation-heading"><h1>{retainedConversation.title}</h1><p><BookOpen size={15} />{scopeLabel(retainedConversation.scopeLibraries ?? [retainedConversation.libraryId], libraries)}</p></div>
                {retainedDetail!.turns.map(turn => <article className="turn" key={turn.id}>
                  <Question text={turn.question} />
                  <AnswerCard turn={turn} onCitation={index => {
                    const id = turn.evidence[index]?.documentId
                    if (id != null) openReader({ kind: 'citation', id, conversationId: activeId, turnId: turn.id, index })
                  }} />
                  <div className="answer-tools">
                    <AnswerFeedback conversation={activeId} turn={turn.id} available={!turn.evidence.some(item => item.unavailable)}
                      verified={conversationVerified} readOnly={retainedConversation.state !== 'ACTIVE' || retainedConversation.apiManaged} />
                    <AnswerNote conversation={activeId} turn={turn.id} available={!turn.evidence.some(item => item.unavailable)}
                      verified={conversationVerified} onOpen={id => navigate({ page: 'notes', id })} />
                  </div>
                </article>)}
                {attempt && !retainedDetail!.turns.some(turn => turn.id === attempt.turnId) && <div className="pending-turn">
                  <Question text={attempt.request.question} />
                  {attempt.phase === 'UNRESOLVED'
                    ? <div className="error-row" role="alert">
                      <span>{attempt.message}</span>
                      {attempt.retry ? <button type="button" onClick={() => {
                        setStopMessages(previous => ({ ...previous, [activeId]: '' }))
                        void recheck(activeId, true)
                      }}>重试提交</button>
                        : <button type="button" onClick={() => void recheck(activeId)}>核对结果</button>}
                    </div>
                    : <><Feedback loading={generationLabels[attempt.phase]} />{attempt.text && <p className="live-answer">{attempt.text}</p>}</>}
                </div>}
                {!retainedDetail!.turns.length && !attempt && <p className="empty">这段对话还没有消息。</p>}
              </div>}
            </div>}
          {view.page === 'libraries' && <RoutePage title={libraries.find(item => item.id === view.id)?.name || '知识库'}>
            <div className="page-sheet"><LibraryPanel libraries={libraries} status={librariesStatus} libraryId={view.id} userId={user.id}
              filter={nav.catalog ?? {}} onFilter={catalog => { rememberScroll(); nav.go({ page: 'libraries', id: view.id }, { catalog }) }}
              onSelect={id => navigate({ page: 'libraries', id })} onRead={id => openReader({ kind: 'document', id })} /></div>
          </RoutePage>}
          {view.page === 'notes' && <RoutePage title="我的笔记">
            <div className="page-sheet"><NotesPanel notes={notes} status={notesStatus} noteId={view.id} accountId={user.id}
              unsaved={noteUnsaved} recoverable={noteDraftRecoverable}
              citation={(conversationId, turnId, index, id) => openReader({ kind: 'citation', id, conversationId, turnId, index })}
              read={id => openReader({ kind: 'document', id })} onSelect={id => navigate({ page: 'notes', id })} /></div>
          </RoutePage>}
          {view.page === 'search' && <RoutePage title="企业搜索">
            <div className="page-sheet"><SearchPanel libraries={libraries} input={nav.search}
              onSearch={submitSearch} historyError={searchHistory.error}
              onRead={(id, query) => openReader({ kind: 'document', id, query })} /></div>
          </RoutePage>}
          {view.page === 'favorites' && <FavoritesPage read={id => openReader({ kind: 'document', id })} />}
          {view.page === 'tasks' && <TasksPage key={nav.key} signals={signals} signalError={signalError} libraries={libraries} userId={user.id}
            reloadSignals={() => void signalQuery.refetch()} target={nav.task} read={id => openReader({ kind: 'document', id })} />}
          {view.page === 'documents' && view.id != null && <div className="route-page inline-reader">
            <button type="button" className="back-link" onClick={() => navigate({ page: 'home' })}><ArrowLeft size={17} />返回工作台</button>
            <Reader key={view.id} target={{ kind: 'document', id: view.id }} libraries={libraries} onRead={setRecent} onHidden={hideDocument} dark={dark} />
          </div>}
          {view.page === 'missing' && <RoutePage title="页面不可用">
            <button type="button" className="back-link" onClick={() => navigate({ page: 'home' })}><ArrowLeft size={17} />返回工作台</button>
          </RoutePage>}
          </div>
        </div>
        {activeId != null && conversation && conversationVerified && <div className="chat-bottom"><div className="chat-bottom-inner">
          {observer.isError && <Feedback error={problem(observer.error)} retry={() => void observer.refetch()} />}
          {activeRecord && <div className="generation-actions">
            <Feedback loading={generationLabels[activeRecord.state]} />
            <button type="button" className="back-link" disabled={stopping || activeRecord.state === 'CANCEL_REQUESTED'} onClick={() => void stop()}>停止生成</button>
          </div>}
          {stopMessages[activeId] && <p className="updated" role="status">{stopMessages[activeId]}</p>}
          {readOnly ? <p className="empty">{conversation.apiManaged ? '此会话由 API 管理，仅供查看。'
            : conversation.state !== 'ACTIVE' ? '此会话已归档，仅供查看。' : '此会话已满，请开始新对话。'}</p> : composer}
        </div></div>}
      </main>
    </div>
    {drawerOpen && <Modal className="mobile-drawer" title="工作台导航" onClose={() => setDrawerOpen(false)}>
      <Sidebar {...sidebar} onClose={() => setDrawerOpen(false)} />
    </Modal>}
    {reader && <Modal className="reader" title="原文阅读" onClose={() => { if (confirmCommentLeave()) nav.close() }}>
      <Reader key={reader.kind === 'citation' ? `citation:${reader.conversationId}:${reader.turnId}:${reader.index}` : `document:${reader.id}:${reader.commentId ?? ''}`}
        target={reader} libraries={libraries} onRead={setRecent} onHidden={hideDocument} dark={dark} />
    </Modal>}
    {quick && <QuickSearch restore={quick.restore} close={() => setQuick(undefined)} libraries={libraries}
      scope={quick.restore?.scope ?? (view.page === 'search' ? nav.search?.libraryIds ?? [] : view.page === 'libraries' && view.id != null ? [view.id] : [])}
      browse={() => { if (view.page !== 'search') navigate({ page: 'search' }) }}
      submit={input => submitSearch(input, true)} onRead={context => openReader({ kind: 'document', id: context.documentId, query: context.query }, context)} />}
    {managedConversation != null && <ConversationActions key={managedConversation} id={managedConversation}
      localBusy={!!attempts[managedConversation] && attempts[managedConversation].phase !== 'UNRESOLVED'}
      hasDraft={!!drafts[managedConversation]?.trim()} onClose={closeManagement} onDeleted={deletedConversation}
      onDirtyChange={dirty => { managementUnsaved.current = dirty }} onBusyChange={value => { managementBusy.current = value }} />}
  </div>
}

