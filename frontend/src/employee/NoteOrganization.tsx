import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { FolderOpen, Search } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { NoteGroup, NoteGroupKind, NoteOrganization, NoteSearch } from './data/types'
import { Feedback, Modal } from './WorkspaceParts'
import './NoteOrganization.css'

const groupsKey = ['note-groups'] as const
const organizationKey = ['note-organization'] as const
const labels: Record<NoteGroupKind, string> = { FOLDER: '文件夹', TAG: '标签' }

function deadline(signal?: AbortSignal) {
  const timeout = AbortSignal.timeout(10_000)
  return signal ? AbortSignal.any([signal, timeout]) : timeout
}

function useNoteGroups(enabled = true) {
  return useQuery({
    queryKey: groupsKey,
    queryFn: ({ signal }) => client.noteGroups(deadline(signal)),
    enabled, retry: false, gcTime: 0, refetchInterval: 8_000, refetchOnMount: 'always',
  })
}

export function useNoteFilters(visible: boolean) {
  const [filters, setFilters] = useState<NoteSearch>({ q: '' })
  const [query, setQuery] = useState('')
  const groups = useNoteGroups(visible)
  const validGroups = groups.isFetchedAfterMount && !groups.isError ? groups.data : undefined
  const target = filters.q.trim()
  useEffect(() => {
    if (!target) { setQuery(''); return }
    const timer = setTimeout(() => setQuery(target), 250)
    return () => clearTimeout(timer)
  }, [target])
  useEffect(() => {
    if (!visible || !validGroups) return
    const { folderId, tagId } = filters
    const missingFolder = folderId !== undefined && folderId !== 0 && !validGroups.some(group => group.id === folderId)
    const missingTag = tagId !== undefined && !validGroups.some(group => group.id === tagId)
    if (missingFolder || missingTag) setFilters(value => ({
      ...value,
      folderId: missingFolder ? undefined : value.folderId,
      tagId: missingTag ? undefined : value.tagId,
    }))
  }, [visible, validGroups, filters])
  const filtered = !!target || filters.folderId !== undefined || filters.tagId !== undefined
  const searching = target !== query
  const search = useQuery({
    queryKey: ['notes', 'search', query, filters.folderId, filters.tagId],
    queryFn: ({ signal }) => client.searchNotes({ ...filters, q: query }, deadline(signal)),
    enabled: visible && filtered && !searching, retry: false, gcTime: 0, refetchInterval: 8_000,
  })
  return { filters, setFilters, groups, validGroups, filtered, searching, search }
}

export function NoteFilters({ state }: { state: ReturnType<typeof useNoteFilters> }) {
  const [managing, setManaging] = useState(false)
  const { filters, setFilters, groups, validGroups, filtered } = state
  return <section className="note-organization-filters" aria-label="笔记筛选">
    <label className="note-list-search">
      <Search size={17} aria-hidden="true" />
      <input type="search" aria-label="检索我的笔记" placeholder="搜索标题或正文" value={filters.q} maxLength={256}
        onChange={event => setFilters({ ...filters, q: event.target.value })} />
    </label>
    <div className="filters-grid note-organization-picks">
      <label>文件夹
        <select aria-label="按文件夹筛选笔记" value={validGroups ? filters.folderId ?? '' : ''}
          disabled={!validGroups} onChange={event => setFilters({ ...filters, folderId: event.target.value ? Number(event.target.value) : undefined })}>
          <option value="">全部文件夹</option><option value="0">未归档</option>
          {validGroups?.filter(group => group.kind === 'FOLDER').map(group => <option key={group.id} value={group.id}>{group.name}</option>)}
        </select>
      </label>
      <label>标签
        <select aria-label="按标签筛选笔记" value={validGroups ? filters.tagId ?? '' : ''}
          disabled={!validGroups} onChange={event => setFilters({ ...filters, tagId: event.target.value ? Number(event.target.value) : undefined })}>
          <option value="">全部标签</option>
          {validGroups?.filter(group => group.kind === 'TAG').map(group => <option key={group.id} value={group.id}>{group.name}</option>)}
        </select>
      </label>
    </div>
    <div className="note-group-actions">
      <button type="button" className="back-link" onClick={() => setManaging(true)}><FolderOpen size={16} aria-hidden="true" />管理分类</button>
      {filtered && <button type="button" className="back-link" onClick={() => setFilters({ q: '' })}>清除笔记筛选</button>}
    </div>
    {groups.isError && !managing && <Feedback error="无法读取分类。" retry={() => void groups.refetch()} />}
    {managing && <NoteGroupManager onClose={() => setManaging(false)} />}
  </section>
}

function NoteGroupManager({ onClose }: { onClose: () => void }) {
  const cache = useQueryClient()
  const groups = useNoteGroups()
  const rows = groups.isFetchedAfterMount && !groups.isError ? groups.data : undefined
  const [kind, setKind] = useState<NoteGroupKind>('FOLDER')
  const [name, setName] = useState('')
  const [editing, setEditing] = useState<NoteGroup>()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const lock = useRef(false)
  const operation = useRef<AbortController>(null)
  useEffect(() => () => operation.current?.abort(), [])
  const category = rows?.filter(group => group.kind === kind) ?? []
  const latest = editing && rows?.find(group => group.id === editing.id)
  const changed = !!editing && !!rows && latest?.version !== editing.version

  async function mutate(action: (signal: AbortSignal) => Promise<unknown>) {
    if (!rows || lock.current) return
    lock.current = true
    const controller = new AbortController()
    operation.current = controller
    setSaving(true)
    setError('')
    try {
      await action(deadline(controller.signal))
      setEditing(undefined)
      setName('')
    } catch (failure) {
      if (!aborted(failure)) setError(problem(failure))
    } finally {
      await Promise.all([
        cache.invalidateQueries({ queryKey: groupsKey }),
        cache.invalidateQueries({ queryKey: organizationKey }),
        cache.invalidateQueries({ queryKey: ['notes'] }),
      ])
      lock.current = false
      operation.current = null
      setSaving(false)
    }
  }

  function reset() {
    setEditing(undefined)
    setName('')
    setError('')
  }

  return <Modal title="管理笔记分类" className="info-modal" onClose={() => { if (!lock.current) onClose() }}>
    <div className="panel-body note-group-panel">
      <form className="filters-grid note-group-form" onSubmit={event => {
        event.preventDefault()
        const value = name.trim()
        if (!value || changed || (!editing && category.length >= 100)) return
        void mutate(signal => editing ? client.renameNoteGroup(editing.id, editing.version, value, signal)
          : client.createNoteGroup(kind, value, signal))
      }}>
        <label>分类类型
          <select aria-label="分类类型" value={kind} disabled={saving}
            onChange={event => { setKind(event.target.value as NoteGroupKind); reset() }}>
            <option value="FOLDER">文件夹</option><option value="TAG">标签</option>
          </select>
        </label>
        <label>分类名称
          <input aria-label="分类名称" value={name} maxLength={120} disabled={saving || !rows}
            onChange={event => { setName(event.target.value); setError('') }} placeholder={`输入${labels[kind]}名称`} />
        </label>
        <div className="note-group-actions">
          <button type="submit" className="primary-button"
            disabled={saving || !rows || !name.trim() || [...name.trim()].length > 60 || changed || !editing && category.length >= 100}>
            {editing ? '保存分类名称' : '创建分类'}
          </button>
          {editing && <button type="button" disabled={saving} className="back-link" onClick={reset}>取消改名</button>}
        </div>
      </form>
      {changed && <div className="note-group-change">
        <p role="status">该分类已在另一页面修改。{latest ? '请载入当前分类后再改名。' : '该分类已删除。'}</p>
        {latest && <button type="button" className="back-link" onClick={() => { setEditing(latest); setName(latest.name); setError('') }}>载入当前分类</button>}
      </div>}
      {error && <Feedback error={error} />}
      {groups.isError ? <Feedback error={problem(groups.error)} retry={() => void groups.refetch()} />
        : !rows ? <Feedback loading="正在读取笔记分类…" />
          : <section aria-label={labels[kind] + '列表'}>
            {category.length === 0 && <p className="empty">还没有{labels[kind]}。</p>}
            <ul className="note-group-list">
              {category.map(group => <li key={group.id}>
                <span>{group.name}</span>
                <div className="note-group-actions">
                  <button type="button" className="back-link" disabled={saving} aria-label={'重命名分类：' + group.name}
                    onClick={() => { setEditing(group); setName(group.name); setError('') }}>改名</button>
                  <button type="button" className="back-link note-group-remove" disabled={saving} aria-label={'删除分类：' + group.name}
                    onClick={() => {
                      if (lock.current || !window.confirm(`删除${labels[group.kind]}「${group.name}」？相关笔记会保留。`)) return
                      void mutate(signal => client.deleteNoteGroup(group.id, group.version, signal))
                    }}>删除</button>
                </div>
              </li>)}
            </ul>
          </section>}
      {rows && category.length >= 100 && <p className="updated">每人最多100个{labels[kind]}。</p>}
    </div>
  </Modal>
}

function sameAssignment(a: NoteOrganization, b: NoteOrganization) {
  return a.folderId === b.folderId && a.tagIds.length === b.tagIds.length && a.tagIds.every(id => b.tagIds.includes(id))
}

export function NoteFiling({ id, onClose, onUnavailable }: { id: number; onClose: () => void; onUnavailable: () => void }) {
  const cache = useQueryClient()
  const groups = useNoteGroups()
  const current = useQuery({
    queryKey: [...organizationKey, id],
    queryFn: ({ signal }) => client.noteOrganization(id, deadline(signal)),
    retry: false, gcTime: 0, refetchInterval: 8_000, refetchOnMount: 'always',
  })
  const [draft, setDraft] = useState<NoteOrganization>()
  const [saving, setSaving] = useState(false)
  const [error, setError] = useState('')
  const lock = useRef(false)
  const operation = useRef<AbortController>(null)
  useEffect(() => () => operation.current?.abort(), [])
  const actual = current.isFetchedAfterMount && !current.isError ? current.data : undefined
  const rows = groups.isFetchedAfterMount && !groups.isError ? groups.data : undefined
  const value = draft ?? actual
  const changed = !!draft && !!actual && draft.version !== actual.version
  const unknownGroup = !!value && !!rows && [value.folderId, ...value.tagIds].some(groupId =>
    groupId !== null && !rows.some(group => group.id === groupId))
  const canSave = !!actual && !!draft && !!rows && !changed && !unknownGroup && !sameAssignment(draft, actual)

  async function save() {
    if (!canSave || !draft || lock.current) return
    lock.current = true
    const controller = new AbortController()
    operation.current = controller
    setSaving(true)
    setError('')
    try {
      await client.organizeNote(id, draft, deadline(controller.signal))
      void cache.invalidateQueries({ queryKey: ['notes'] })
      onClose()
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure))
        if (failure instanceof ApiError && [401, 403, 404].includes(failure.status)) onUnavailable()
        void current.refetch()
        void groups.refetch()
      }
    } finally {
      lock.current = false
      operation.current = null
      setSaving(false)
    }
  }

  return <Modal title="整理笔记分类" className="info-modal" onClose={() => { if (!lock.current) onClose() }}>
    <div className="panel-body note-group-panel">
      {error && <Feedback error={error} />}
      {current.isError || groups.isError
        ? <Feedback error="无法核对当前分类。" retry={() => { void current.refetch(); void groups.refetch() }} />
        : !actual || !value || !rows ? <Feedback loading="正在读取笔记分类…" /> : <>
          {(changed || unknownGroup) && <div className="note-group-change">
            <p role="status">{unknownGroup ? '所选分类已删除。' : '分类已在另一页面修改。'}载入当前分类后可重新选择。</p>
            <button type="button" className="back-link" onClick={() => { setDraft(undefined); setError('') }}>载入当前分类</button>
          </div>}
          <div className="filters-grid">
            <label>所属文件夹
              <select aria-label="笔记所属文件夹" value={value.folderId ?? ''} disabled={saving || changed || unknownGroup}
                onChange={event => setDraft({ ...value, folderId: event.target.value ? Number(event.target.value) : null })}>
                <option value="">未归档</option>
                {rows.filter(group => group.kind === 'FOLDER').map(group => <option key={group.id} value={group.id}>{group.name}</option>)}
              </select>
            </label>
          </div>
          <fieldset className="note-tag-picker" disabled={saving || changed || unknownGroup}>
            <legend>标签 · 已选 {value.tagIds.length}/10</legend>
            {rows.filter(group => group.kind === 'TAG').map(group => {
              const selected = value.tagIds.includes(group.id)
              return <label key={group.id}>
                <input type="checkbox" checked={selected} disabled={!selected && value.tagIds.length >= 10}
                  onChange={event => setDraft({ ...value, tagIds: event.target.checked ? [...value.tagIds, group.id] : value.tagIds.filter(id => id !== group.id) })} />
                <span>{group.name}</span>
              </label>
            })}
            {!rows.some(group => group.kind === 'TAG') && <p className="updated">可在笔记列表的“管理分类”中创建标签。</p>}
          </fieldset>
          <div className="note-group-actions">
            <button type="button" className="primary-button" disabled={!canSave || saving} onClick={() => void save()}>保存归类</button>
          </div>
        </>}
    </div>
  </Modal>
}
