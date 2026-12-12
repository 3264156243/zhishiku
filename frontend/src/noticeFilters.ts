const tasks = new Set(['REVIEW', 'REVIEW_REMINDER', 'RETURNED', 'GOVERNANCE', 'ACCESS_REQUEST', 'SYNC_FAILED'])

export function filterNotices<T extends { key: string; kind: string; read: boolean }>(items: T[], filter: string) {
  return [...new Map(items.map(item => [item.key, item])).values()].filter(item =>
    filter === '未读' ? !item.read : filter === '待办' ? tasks.has(item.kind) : true)
}

export const noticeCursor = (cursor?: string) => cursor ? '?cursor=' + encodeURIComponent(cursor) : ''

export function noticeSignal(signal?: AbortSignal) {
  const deadline = AbortSignal.timeout(8000)
  return signal ? AbortSignal.any([signal, deadline]) : deadline
}
