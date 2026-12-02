import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Star } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import { Feedback } from './WorkspaceParts'

export const favoritesKey = ['favorites'] as const
export function useFavorites(watch = false) {
  return useQuery({
    queryKey: favoritesKey, queryFn: ({ signal }) => client.listFavorites(signal),
    enabled: watch, refetchInterval: watch ? 5_000 : false,
  })
}

export function FavoriteAction({ id, title }: { id: number; title: string }) {
  const list = useFavorites()
  const cache = useQueryClient()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const selected = !list.isError && list.data?.some(item => item.documentId === id) === true

  async function toggle() {
    if (saving || list.isError || !list.data) return
    setSaving(true)
    setError('')
    try { await client.setFavorite(id, !selected) }
    catch (failure) { if (!aborted(failure)) setError(problem(failure)) }
    finally {
      await cache.invalidateQueries({ queryKey: favoritesKey })
      setSaving(false)
    }
  }

  return <div className="favorite-action">
    <button type="button" className="back-link" aria-label={(selected ? '取消收藏 ' : '收藏 ') + title}
      aria-pressed={selected} disabled={saving || !list.data || list.isError} onClick={() => void toggle()}
      title={list.isError ? problem(list.error) : undefined}>
      <Star size={16} fill={selected ? 'currentColor' : 'none'} />{saving ? '处理中…' : selected ? '已收藏' : '收藏'}
    </button>
    {error && <Feedback error={error} />}
  </div>
}

