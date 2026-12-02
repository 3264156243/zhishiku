import { useQuery } from '@tanstack/react-query'
import { client, problem } from './data/api'
import type { CatalogFilter, Folder } from './data/types'
import { Feedback } from './WorkspaceParts'

function folderLabel(folder: Folder, folders: Folder[]) {
  const trail = [folder.name]
  const seen = new Set([folder.id])
  let parent = folders.find(item => item.id === folder.parentId)
  while (parent && !seen.has(parent.id)) {
    trail.unshift(parent.name)
    seen.add(parent.id)
    const parentId = parent.parentId
    parent = folders.find(item => item.id === parentId)
  }
  return trail.join(' / ')
}

export function CatalogFields({ libraryId, filter, change }: {
  libraryId: number; filter: CatalogFilter; change: (next: CatalogFilter) => void
}) {
  const folders = useQuery({
    queryKey: ['folders', libraryId], queryFn: ({ signal }) => client.listFolders(libraryId, signal),
  })
  const tags = useQuery({
    queryKey: ['tags', libraryId], queryFn: ({ signal }) => client.listTags(libraryId, signal),
  })
  const rows = folders.isError ? [] : folders.data ?? []
  const labels = tags.isError ? [] : tags.data ?? []
  function value(input: string) { return input === '' ? undefined : Number(input) }
  return <>
    <label>目录<select aria-label="目录" value={filter.folderId ?? ''} onChange={event => change({ ...filter, folderId: value(event.target.value) })}>
      <option value="">全部目录</option>
      <option value="0">未归档到目录</option>
      {filter.folderId && !rows.some(item => item.id === filter.folderId) && <option value={filter.folderId}>所选目录</option>}
      {rows.map(item => <option key={item.id} value={item.id}>{folderLabel(item, rows)}</option>)}
    </select></label>
    <label>标签<select aria-label="标签" value={filter.tagId ?? ''} onChange={event => change({ ...filter, tagId: value(event.target.value) })}>
      <option value="">全部标签</option>
      {filter.tagId && !labels.some(item => item.id === filter.tagId) && <option value={filter.tagId}>所选标签</option>}
      {labels.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}
    </select></label>
    {folders.isError && <Feedback error={problem(folders.error)} retry={() => void folders.refetch()} />}
    {tags.isError && <Feedback error={problem(tags.error)} retry={() => void tags.refetch()} />}
    {(folders.isPending || tags.isPending) && <Feedback loading="正在读取目录与标签…" />}
  </>
}

