import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowRight, Bell, FileText, Star, RefreshCw } from 'lucide-react'
import { filterNotices } from '../noticeFilters'
import { aborted, client, problem } from './data/api'
import { accessPermissionLabel, refreshAccess } from './data/access'
import type { Library, Notice, PersonalRequest, WorkspaceSignals } from './data/types'
import type { TaskTarget } from './navigation'
import { Feedback, Modal } from './WorkspaceParts'
import { FavoriteAction, useFavorites } from './FavoriteAction'
import { ContributionHistory, ReviewRecordDetails } from './Contributions'
import { AccessRequestForm } from './AccessRequestForm'

export const signalsKey = ['workspace-signals'] as const

export function RoutePage({ title, children }: { title: string; children: ReactNode }) {
  return <section className="route-page" aria-label={title}>
    <h1 className="page-heading">{title}</h1>
    {children}
  </section>
}

export function FavoritesPage({ read }: { read: (id: number) => void }) {
  const favorites = useFavorites()
  const rows = favorites.isError ? [] : favorites.data ?? []
  return <RoutePage title="我的收藏"><div className="page-sheet panel-body">
    {favorites.isError ? <Feedback error={problem(favorites.error)} retry={() => void favorites.refetch()} />
      : favorites.isPending ? <Feedback loading="正在读取收藏…" />
      : !rows.length ? <p className="empty">暂无当前可读的收藏。</p>
      : rows.map(item => <div key={item.documentId} className="search-row">
        <button className="panel-row" type="button" onClick={() => read(item.documentId)}>
          <Star size={19} /><span className="tile-copy"><strong>{item.title}</strong><small>{item.libraryName}</small></span><ArrowRight size={17} />
        </button>
        <FavoriteAction id={item.documentId} title={item.title} />
      </div>)}
  </div></RoutePage>
}

const requestLabels: Record<string, string> = {
  PENDING: '待审批', APPROVED: '已批准', REJECTED: '已拒绝', WITHDRAWN: '已撤回', REVOKED: '已撤销', EXPIRED: '已到期',
}

function TaskPager({ page, hasNext, pending, previous, next }: {
  page: number; hasNext: boolean; pending: boolean; previous: () => void; next: () => void
}) {
  if (page <= 1 && !hasNext) return null
  return <div className="pager">
    <button className="back-link" type="button" disabled={page <= 1 || pending} onClick={previous}>上一页</button>
    <span>第 {page} 页</span>
    <button className="back-link" type="button" disabled={!hasNext || pending} onClick={next}>下一页</button>
  </div>
}

export function TasksPage({ signals, signalError, reloadSignals, read, target, libraries, userId }: {
  signals?: WorkspaceSignals; signalError?: string; reloadSignals: () => void
  read: (id: number) => void; target?: TaskTarget
  libraries: Library[]; userId: number
}) {
  const cache = useQueryClient()
  const [requestsCursor, setRequestsCursor] = useState<number[]>([])
  const [requestAnchor, setRequestAnchor] = useState(target?.kind === 'request' ? target.id : undefined)
  const [application, setApplication] = useState(false)
  const [requestError, setRequestError] = useState('')
  const [requestMessage, setRequestMessage] = useState('')
  const [withdrawing, setWithdrawing] = useState<number>()
  const withdrawal = useRef<AbortController>(null)
  const [reviewsCursor, setReviewsCursor] = useState<number[]>([])
  const [libraryId, setLibraryId] = useState<number>()
  const [contributionId, setContributionId] = useState<number>()
  const [expandedReview, setExpandedReview] = useState<string>()
  const selectedLibrary = libraries.find(library => library.id === libraryId)
  const before = requestsCursor.at(-1) ?? (requestAnchor == null ? undefined : requestAnchor + 1)
  const requests = useQuery({
    queryKey: ['my-requests', before],
    queryFn: ({ signal }) => client.myRequests(before, signal), refetchInterval: 5_000,
  })
  const reviews = useQuery({
    queryKey: ['my-reviews', reviewsCursor.at(-1)],
    queryFn: ({ signal }) => client.myReviews(reviewsCursor.at(-1), signal),
    refetchInterval: 5_000,
  })
  const parses = signals?.items.filter(item => item.kind === 'PARSE_RESULT') ?? []
  const selected = useRef<HTMLElement | null>(null)
  const focused = useRef('')

  useEffect(() => () => withdrawal.current?.abort(), [])
  useEffect(() => {
    const now = Date.now()
    const delays = (requests.data?.items ?? []).filter(item => item.state === 'APPROVED' && item.expiresAt)
      .map(item => Date.parse(item.expiresAt!) - (item.serverTime ? Date.parse(item.serverTime) + now - requests.dataUpdatedAt : now))
      .filter(delay => delay > 0)
    if (!delays.length) return
    const wait = Math.min(Math.min(...delays) + 100, 2_147_483_647)
    const timer = window.setTimeout(() => void refreshAccess(cache), wait)
    return () => window.clearTimeout(timer)
  }, [cache, requests.data, requests.dataUpdatedAt])

  useEffect(() => {
    if (!target || !selected.current) return
    const key = target.kind + ':' + target.id
    if (focused.current === key) return
    focused.current = key
    selected.current.scrollIntoView({ block: 'center' })
  }, [target, requests.data, reviews.data, signals])

  function showLatest(message = '') {
    setApplication(false)
    setRequestsCursor([])
    setRequestAnchor(undefined)
    setRequestError('')
    setRequestMessage(message)
    void cache.invalidateQueries({ queryKey: ['my-requests'] })
  }

  async function withdraw(item: PersonalRequest) {
    if (withdrawal.current || item.state !== 'PENDING' || item.version == null) return
    const controller = new AbortController()
    withdrawal.current = controller
    setWithdrawing(item.id)
    setRequestError('')
    setRequestMessage('')
    try {
      await client.withdrawAccessRequest(item.id, item.version, controller.signal)
      setRequestMessage('申请已撤回。')
    } catch (failure) {
      if (!controller.signal.aborted) setRequestError(problem(failure))
    } finally {
      if (!controller.signal.aborted) {
        await cache.invalidateQueries({ queryKey: ['my-requests'] })
        setWithdrawing(undefined)
      }
      withdrawal.current = null
    }
  }

  return <RoutePage title="个人任务">
    <section className="page-sheet task-section" aria-labelledby="task-contributions">
      <h2 id="task-contributions">本人导入与处理</h2>
      <label className="contribution-select">从知识库查看
        <select value={selectedLibrary?.id ?? ''} onChange={event => {
          setLibraryId(Number(event.target.value) || undefined)
          setContributionId(undefined)
        }}>
          <option value="">选择知识库</option>
          {libraries.map(library => <option key={library.id} value={library.id}>{library.name}</option>)}
        </select>
      </label>
      {!libraries.length && <p className="empty">当前没有可访问的知识库。</p>}
      {selectedLibrary && <ContributionHistory library={selectedLibrary} userId={userId} onRead={read}
        selected={contributionId} select={setContributionId} />}
    </section>
    <section className="page-sheet task-section" aria-labelledby="task-requests">
      <div className="task-heading-actions">
        <h2 id="task-requests">我的访问申请</h2>
        <button className="back-link" type="button" onClick={() => setApplication(true)}>申请临时访问</button>
      </div>
      {application && <AccessRequestForm onClose={() => setApplication(false)}
        onSubmitted={() => showLatest('申请已提交，可在此查看审批结果。')} onExisting={() => showLatest()} />}
      {requestAnchor != null && <button className="back-link" type="button" onClick={() => showLatest()}>查看最新申请</button>}
      {requestError && <Feedback error={requestError} />}
      {requestMessage && <p className="updated" role="status">{requestMessage}</p>}
      {requests.isError ? <Feedback error={problem(requests.error)} retry={() => void requests.refetch()} />
        : requests.isPending ? <Feedback loading="正在读取申请…" />
        : !requests.data.items.length ? <p className="empty">暂无访问申请。</p>
        : requests.data.items.map(item => {
          const focus = target?.kind === 'request' && target.id === item.id
          return <article className="task-row" key={item.id} ref={focus ? selected : undefined} data-task-target={focus || undefined}>
            <div className="tile-copy access-request-copy"><strong>{item.libraryName}</strong>
              <small>申请 {item.requestedPermissions.map(accessPermissionLabel).join('、')}{item.durationDays != null && ' · ' + item.durationDays + ' 天'}</small>
              {!!item.grantedPermissions?.length && <small>
                {item.state === 'APPROVED' ? '获准 ' : '曾获准 '}{item.grantedPermissions.map(accessPermissionLabel).join('、')}
              </small>}
              {item.reason && <p>{item.reason}</p>}
              {item.reviewerName && <small>审批人 · {item.reviewerName}</small>}
              {item.comment && <p>审批意见 · {item.comment}</p>}
              {item.revocationComment && <p>撤销说明 · {item.revocationComment}</p>}
              {item.expiresAt && <small>到期 {new Date(item.expiresAt).toLocaleString('zh-CN')}</small>}
              {item.state === 'PENDING' && item.version != null && <button className="back-link" type="button"
                disabled={withdrawing != null} onClick={() => void withdraw(item)}>{withdrawing === item.id ? '正在撤回…' : '撤回申请'}</button>}
            </div>
            <span className="source-tag">{requestLabels[item.state] ?? item.state}</span>
          </article>
        })}
      <TaskPager page={requestsCursor.length + 1} hasNext={!requests.isError && !!requests.data?.nextBefore}
        pending={requests.isFetching} previous={() => setRequestsCursor(items => items.slice(0, -1))}
        next={() => { if (requests.data?.nextBefore) setRequestsCursor(items => [...items, requests.data!.nextBefore!]) }} />
    </section>
    <section className="page-sheet task-section" aria-labelledby="task-reviews">
      <h2 id="task-reviews">我的送审资料</h2>
      {reviews.isError ? <Feedback error={problem(reviews.error)} retry={() => void reviews.refetch()} />
        : reviews.isPending ? <Feedback loading="正在读取送审状态…" />
        : !reviews.data.items.length ? <p className="empty">暂无待审或退回的送审资料。</p>
        : reviews.data.items.map(item => {
          const focus = target?.kind === 'review' && target.id === item.documentId
          const key = item.documentId + ':' + item.revision
          return <article className="task-row" key={key}
            ref={focus ? selected : undefined} data-task-target={focus || undefined}>
            <div className="tile-copy">
              <strong>{item.title}</strong><small>{item.library}{item.revision > 0 && ' · 修订 V' + item.revision}</small>
              {item.reason && <p>{item.reason}</p>}
              <button className="back-link" type="button" aria-expanded={expandedReview === key}
                onClick={() => setExpandedReview(previous => previous === key ? undefined : key)}>审核指引</button>
              {expandedReview === key && <ReviewRecordDetails item={item} onRead={read} />}
            </div>
            <span className="source-tag">{item.state === 'PENDING' ? '待审核' : item.state === 'DRAFT' ? '已退回' : item.state}</span>
          </article>
        })}
      <TaskPager page={reviewsCursor.length + 1} hasNext={!reviews.isError && !!reviews.data?.nextBefore}
        pending={reviews.isFetching} previous={() => setReviewsCursor(items => items.slice(0, -1))}
        next={() => { if (reviews.data?.nextBefore) setReviewsCursor(items => [...items, reviews.data!.nextBefore!]) }} />
    </section>
    <section className="page-sheet task-section" aria-labelledby="task-parses">
      <h2 id="task-parses">最近解析结果</h2>
      {signalError ? <Feedback error={signalError} retry={reloadSignals} />
        : !signals ? <Feedback loading="正在读取解析结果…" />
        : !parses.length ? <p className="empty">暂无解析结果通知。</p>
        : parses.map(item => {
          const focus = target?.kind === 'parse' && target.id === item.documentId
          return <article className="task-row" key={item.key} ref={focus ? selected : undefined} data-task-target={focus || undefined}>
            <div className="tile-copy"><strong>{item.title}</strong><small>{item.detail}</small></div>
            {item.documentId != null && <button className="back-link" type="button" onClick={() => read(item.documentId!)}>查看资料</button>}
          </article>
        })}
    </section>
  </RoutePage>
}

const noticeLabels: Record<string, string> = {
  SYNC_FAILED: '同步失败',
  REVIEW: '待审核', RETURNED: '已退回', GOVERNANCE: '有效期提醒', MENTION: '评论提及',
  ACCESS_REQUEST: '访问审批', ACCESS_RESULT: '申请结果', PARSE_RESULT: '解析结果', REVIEW_REMINDER: '审核催办',
}
const managementKinds = new Set(['REVIEW', 'REVIEW_REMINDER', 'ACCESS_REQUEST', 'SYNC_FAILED'])

export function Notifications({ signals, error, retry, adminUrl, read, openTask }: {
  signals?: WorkspaceSignals; error?: string; retry: () => void; adminUrl?: string
  read: (id: number, commentId?: number) => void; openTask: (target: TaskTarget) => void
}) {
  const cache = useQueryClient()
  const [open, setOpen] = useState(false)
  const [pending, setPending] = useState<string>()
  const [noticeError, setNoticeError] = useState('')
  const operation = useRef<AbortController>(null)
  const [filter, setFilter] = useState('全部')
  const [cursors, setCursors] = useState<string[]>([])
  const cursor = cursors.at(-1)
  const older = useQuery({
    queryKey: [...signalsKey, 'page', cursor], enabled: open && !!cursor,
    queryFn: ({ signal }) => client.workspaceSignals(signal, cursor),
    refetchInterval: 10000, refetchOnReconnect: 'always', retry: false, gcTime: 0,
  })
  const pageError = cursor ? older.isError ? problem(older.error) : undefined : error
  const page = pageError ? undefined : cursor ? older.data : signals
  const refresh = () => cursor ? void older.refetch() : retry()
  const rows = filterNotices(page?.items ?? [], filter)
  const unread = signals?.items.some(item => !item.read)

  useEffect(() => () => operation.current?.abort(), [])

  function close() {
    setCursors([])
    setFilter('全部')
    operation.current?.abort()
    operation.current = null
    setPending(undefined)
    setOpen(false)
  }

  async function act(item: Notice, follow = false) {
    if (operation.current) return
    const controller = new AbortController()
    operation.current = controller
    setNoticeError('')
    setPending(item.key)
    const signal = controller.signal
    try {
      const mention = follow && item.mentionId != null ? await client.mentionTarget(item.mentionId, signal) : undefined
      const id = mention?.documentId ?? item.documentId
      if (!item.read) {
        await client.readNotice(item.key, signal, cursor)
        void cache.invalidateQueries({ queryKey: signalsKey })
      }
      signal.throwIfAborted()
      if (!follow) return
      close()
      if (managementKinds.has(item.kind) && adminUrl) {
        const url = new URL(adminUrl, location.href)
        if (item.kind === 'SYNC_FAILED') url.searchParams.set('page', 'connectors')
        if (item.kind === 'ACCESS_REQUEST') url.searchParams.set('page', 'accessRequests')
        window.location.assign(url.href)
      } else if (item.kind === 'ACCESS_RESULT' && item.accessRequestId != null) {
        openTask({ kind: 'request', id: item.accessRequestId })
      } else if (item.kind === 'PARSE_RESULT' && id != null) {
        openTask({ kind: 'parse', id })
      } else if (item.kind === 'RETURNED' && id != null) {
        openTask({ kind: 'review', id })
      } else if (id != null) read(id, mention?.commentId)
    } catch (failure) {
      if (!aborted(failure)) setNoticeError(problem(failure))
    } finally {
      if (operation.current === controller) {
        operation.current = null
        setPending(undefined)
      }
    }
  }

  function canFollow(item: Notice) {
    if (managementKinds.has(item.kind)) return !!adminUrl
    return item.documentId != null || item.mentionId != null ||
      item.kind === 'ACCESS_RESULT' && item.accessRequestId != null
  }

  return <>
    <button type="button" className="icon-button notice-trigger" aria-expanded={open}
      aria-label={unread ? '通知，有未读消息' : '通知'} onClick={() => { setNoticeError(''); setOpen(true) }}>
      <Bell size={18} />{!!unread && <span className="unread-dot" />}
    </button>
    {open && <Modal title="通知" className="info-modal" onClose={close}>
      <div className="notice-tools">
        {['全部', '未读', '待办'].map(value => <button type="button" key={value} aria-pressed={value === filter}
          onClick={() => setFilter(value)}>{value}</button>)}
        <button type="button" aria-label="刷新通知" onClick={refresh}><RefreshCw size={16} /></button>
      </div>
      <div className="panel-body notice-list" key={cursor ?? 'first'}>
        {noticeError && <Feedback error={noticeError} />}
        {pageError ? <Feedback error={pageError} retry={refresh} />
          : !page ? <Feedback loading="正在读取通知…" />
          : !rows.length ? <p className="empty">本页暂无{filter === '全部' ? '' : filter}通知。</p>
          : rows.map(item => <article className="notice-row" key={item.key}>
            <div className="notice-meta"><span className="source-tag">{noticeLabels[item.kind] ?? '通知'}</span>
              <span className="updated">{item.read ? '已读' : '未读'}</span>
            </div>
            <strong>{item.title}</strong><p>{item.detail}</p>
            <div className="notice-actions">
              {canFollow(item) && <button type="button" className="back-link" disabled={!!pending} onClick={() => void act(item, true)}>
                <FileText size={15} />查看
              </button>}
              {!item.read && <button type="button" className="back-link" disabled={!!pending} onClick={() => void act(item)}>标为已读</button>}
            </div>
          </article>)}
        <TaskPager page={cursors.length + 1} hasNext={!!page?.nextCursor} pending={!!pending}
          previous={() => setCursors(values => values.slice(0, -1))}
          next={() => { if (page?.nextCursor) setCursors([...cursors, page.nextCursor]) }} />
      </div>
    </Modal>}
  </>
}

