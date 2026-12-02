import { useEffect, useRef, useState } from 'react'
import type { CatalogFilter, SearchInput } from './data/types'
import type { ReadingTarget } from './Reader'

export type Page = 'home' | 'chat' | 'libraries' | 'search' | 'notes' | 'favorites' | 'tasks' | 'documents' | 'missing'
export type View = { page: Page; id?: number }
export type TaskTarget = { kind: 'request' | 'parse' | 'review'; id: number }
export type QuickSearchReturn = { query: string; scope: number[]; scrollTop: number; documentId: number }
type Context = { search?: SearchInput; task?: TaskTarget; catalog?: CatalogFilter }
type Entry = Context & {
  key: string
  session: string
  index: number
  overlay?: { instance: string; path: string; key: string; target: ReadingTarget }
}

const sessionKey = 'zhixu-workspace-navigation'
export function clearWorkspaceNavigation() {
  sessionStorage.removeItem(sessionKey)
  history.replaceState(null, '', '/workspace')
}

const labels: Record<Page, string> = {
  home: '工作台', chat: 'AI 助手', libraries: '知识库', search: '企业搜索',
  notes: '笔记', favorites: '收藏', tasks: '个人任务', documents: '原文阅读', missing: '页面不可用',
}
export function pageLabel(page: Page) { return labels[page] }
export function pathFor({ page, id }: View) {
  if (page === 'home' || page === 'missing') return '/workspace'
  return '/workspace/' + page + (id == null ? '' : '/' + id)
}

function numeric(value: string | null | undefined) {
  if (!value || !/^\d+$/.test(value)) return
  const number = Number(value)
  return Number.isSafeInteger(number) && number > 0 ? number : undefined
}

function viewAt(url: URL): View {
  const parts = url.pathname.replace(/\/$/, '').split('/').slice(1)
  if (parts.length === 1 && parts[0] === 'workspace') {
    const id = numeric(url.searchParams.get('conversation'))
    return id ? { page: 'chat', id } : { page: 'home' }
  }
  if (parts[0] !== 'workspace' || parts.length < 2 || parts.length > 3) return { page: 'missing' }
  const page = parts[1] as Page
  if (page === 'chat' || page === 'libraries' || page === 'notes' || page === 'documents') {
    const id = numeric(parts[2])
    if (!id && (parts.length === 3 || page === 'documents')) return { page: 'missing' }
    return id ? { page, id } : { page }
  }
  return parts.length === 2 && (page === 'favorites' || page === 'search' || page === 'tasks')
    ? { page } : { page: 'missing' }
}

function navigationSession(user: number) {
  const saved = sessionStorage.getItem(sessionKey)
  if (saved?.startsWith(user + ':')) return saved
  const session = user + ':' + crypto.randomUUID()
  sessionStorage.setItem(sessionKey, session)
  return session
}

export function useWorkspaceNavigation(user: number, allowLeave: () => boolean) {
  const [session] = useState(() => navigationSession(user))
  const [instance] = useState(() => crypto.randomUUID())
  const quickOrigins = useRef(new Map<string, QuickSearchReturn>())
  function resolve() {
    const url = new URL(window.location.href)
    const current = history.state?.zhixu as Entry | undefined
    const saved = current?.session === session ? current : undefined
    const route = viewAt(url)
    const origin = saved?.overlay?.instance === instance && route.page === 'documents' &&
      saved.overlay.target.id === route.id ? saved.overlay : undefined
    const quick = origin && saved ? quickOrigins.current.get(saved.key) : undefined
    return {
      view: origin ? viewAt(new URL(origin.path, url.origin)) : route,
      key: origin?.key ?? saved?.key ?? crypto.randomUUID(),
      search: saved?.search,
      task: saved?.task,
      catalog: saved?.catalog,
      reader: quick && origin?.target.kind === 'document' ? { ...origin.target, query: quick.query } : origin?.target,
      readerQuick: quick,
      quickReturn: undefined as QuickSearchReturn | undefined,
      overlay: !!origin,
      index: saved?.index ?? 0,
      href: url.pathname + url.search + url.hash,
    }
  }
  const [route, setRoute] = useState(resolve)
  const latest = useRef(route)
  const closing = useRef(false)
  const restoring = useRef(false)
  function sync() {
    closing.current = false
    const next = resolve()
    if (next.key === latest.current.key) {
      next.search = latest.current.search
      next.task = latest.current.task
      next.catalog = latest.current.catalog
      if (!next.overlay) next.quickReturn = latest.current.readerQuick
    }
    latest.current = next
    setRoute(next)
  }

  useEffect(() => {
    const url = new URL(window.location.href)
    const old = history.state?.zhixu as Entry | undefined
    const path = url.pathname === '/workspace' && numeric(url.searchParams.get('conversation'))
      ? pathFor(latest.current.view) : url.pathname + url.search + url.hash
    function pop() {
      const previous = latest.current
      const next = resolve()
      if (!restoring.current && next.key !== previous.key && !allowLeave()) {
        const destination = history.state?.zhixu as Entry | undefined
        const delta = destination?.session === session && typeof destination.index === 'number'
          ? previous.index - next.index : 0
        if (delta) {
          restoring.current = true
          history.go(delta)
        } else {
          const entry: Entry = {
            key: previous.key, session, index: previous.index, search: previous.search, task: previous.task, catalog: previous.catalog,
          }
          history.pushState({ zhixu: entry }, '', previous.href)
        }
        return
      }
      restoring.current = false
      sync()
    }
    history.replaceState({
      ...history.state,
      zhixu: { key: latest.current.key, session, index: latest.current.index, search: old?.session === session ? old.search : undefined,
        task: old?.session === session ? old.task : undefined, catalog: old?.session === session ? old.catalog : undefined },
    }, '', path)
    latest.current.href = path
    window.addEventListener('popstate', pop)
    return () => window.removeEventListener('popstate', pop)
  }, [])

  function go(view: View, context: Context = {}) {
    const path = pathFor(view)
    if (!latest.current.overlay && path === location.pathname &&
      context.search === latest.current.search && context.task === latest.current.task &&
      context.catalog === latest.current.catalog) return true
    if (!allowLeave()) return false
    history.pushState({ zhixu: { key: crypto.randomUUID(), session, index: latest.current.index + 1, ...context } satisfies Entry }, '', path)
    sync()
    return true
  }

  function open(target: ReadingTarget, quick?: QuickSearchReturn) {
    const current = latest.current
    const savedTarget = quick && target.kind === 'document' ? { kind: target.kind, id: target.id } : target
    const entry: Entry = {
      key: crypto.randomUUID(), session, index: current.index + 1, search: current.search, task: current.task, catalog: current.catalog,
      overlay: { instance, path: pathFor(current.view), key: current.key, target: savedTarget },
    }
    if (quick) quickOrigins.current.set(entry.key, quick)
    history.pushState({ zhixu: entry }, '', pathFor({ page: 'documents', id: target.id }))
    sync()
  }

  function close() {
    if (latest.current.overlay) {
      if (closing.current) return
      closing.current = true
      history.back()
    } else go({ page: 'home' })
  }

  return { ...route, go, open, close, currentKey: () => latest.current.overlay ? undefined : latest.current.key }
}

