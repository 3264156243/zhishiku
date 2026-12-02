import type { QueryClient } from '@tanstack/react-query'

const labels: Record<string, string> = { READ: '阅读', EDIT: '编辑', DOWNLOAD: '下载' }

export function accessPermissionLabel(permission: string) {
  return labels[permission] ?? permission
}

export function refreshAccess(cache: QueryClient) {
  const keys = [
    'libraries', 'my-requests', 'documents', 'search', 'search-quick', 'search-authors',
    'source-document', 'source-citation', 'favorites', 'notes', 'note', 'note-submissions',
    'contribution-document', 'my-reviews',
  ]
  return Promise.all(keys.map(key => cache.invalidateQueries({ queryKey: [key] })))
}

