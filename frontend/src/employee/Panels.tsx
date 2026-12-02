import { useQuery } from '@tanstack/react-query'
import { ArrowLeft, ArrowRight, FileText } from 'lucide-react'
import { client, problem } from './data/api'
import type { CatalogFilter, Library } from './data/types'
import { Feedback } from './WorkspaceParts'
import { CatalogFields } from './CatalogFields'
import { FavoriteAction } from './FavoriteAction'
import { LibraryContributions } from './Contributions'
import { LibraryDirectory, LibraryMetadata } from './LibraryDirectory'

export const librariesKey = ['libraries'] as const
export const documentsKey = (id: number, filter: CatalogFilter) => ['documents', id, filter] as const

export function LibraryPanel({ libraries, libraryId, userId, onSelect, onRead, status, filter, onFilter }: {
  libraries: Library[]
  libraryId?: number
  userId: number
  onSelect: (id?: number) => void
  onRead: (id: number) => void
  status: React.ReactNode
  filter: CatalogFilter
  onFilter: (next: CatalogFilter) => void
}) {
  const library = libraries.find(item => item.id === libraryId)
  const documents = useQuery({
    queryKey: documentsKey(libraryId ?? 0, filter),
    queryFn: ({ signal }) => client.listDocuments(libraryId!, filter, signal),
    enabled: libraryId != null && !!library,
    refetchInterval: 5_000,
  })
  const rows = documents.isError ? [] : documents.data ?? []

  return <div className="panel-body">
    {libraryId == null ? <LibraryDirectory libraries={libraries} userId={userId} status={status} onSelect={onSelect} /> : <>
      <button type="button" className="back-link" onClick={() => onSelect()}><ArrowLeft size={17} />全部知识库</button>
      {library && <LibraryMetadata library={library} userId={userId} />}
      {library && <LibraryContributions key={library.id} library={library} userId={userId} onRead={onRead} />}
      {library && <div className="filters-grid library-filters">
        <CatalogFields libraryId={library.id} filter={filter} change={onFilter} />
        {(filter.folderId != null || filter.tagId != null) && <button type="button" className="back-link" onClick={() => onFilter({})}>清除筛选</button>}
      </div>}
      {!library ? status || <p className="empty">此知识库当前不可用。</p>
        : documents.isError ? <Feedback error={problem(documents.error)} retry={() => void documents.refetch()} />
        : documents.isPending ? <Feedback loading="正在读取资料…" />
        : !rows.length ? <p className="empty">{filter.folderId != null || filter.tagId != null
          ? '当前条件下暂无可阅读的资料。' : '此知识库暂无可阅读的资料。'}</p>
        : rows.map(document => <div key={document.id} className="search-row">
          <button type="button" className="panel-row" onClick={() => onRead(document.id)}>
            <FileText size={20} /><span className="tile-copy"><strong>{document.title}</strong><small>{document.filename}</small></span><ArrowRight size={17} />
          </button>
          {document.status === 'PUBLISHED' && <FavoriteAction id={document.id} title={document.title} />}
        </div>)}
    </>}
  </div>
}

