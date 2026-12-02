import { useEffect, useId, useRef, useState } from 'react'
import type { FormEvent, ReactNode } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowRight, BookOpen, Plus } from 'lucide-react'
import { client, problem } from './data/api'
import type { Library } from './data/types'
import { Feedback, Modal } from './WorkspaceParts'
import { libraryNameError } from '../libraryName'

const groups = [
  { type: 'PERSONAL', title: '我的个人库' },
  { type: 'DEPARTMENT', title: '部门库' },
  { type: 'ENTERPRISE', title: '企业共享' },
  { type: 'LEGACY', title: '未分类' },
] as const
const visibilities: Record<string, string> = {
  OWNER_ONLY: '仅负责人可见', DEPARTMENT_MEMBERS: '直属部门员工可见',
  ENTERPRISE_MEMBERS: '企业成员可见', EXPLICIT_MEMBERS: '授权成员可见',
}
const creationKey = ['library-creation-options'] as const

function groupOf(library: Library) {
  return groups.find(group => group.type === library.libraryType) ?? groups[3]
}

function permitsPersonal(options: unknown) {
  if (!options || typeof options !== 'object' || !('types' in options) || !Array.isArray(options.types)) return false
  return options.types.some(type => type?.libraryType === 'PERSONAL' &&
    Array.isArray(type.visibilities) && type.visibilities.includes('OWNER_ONLY'))
}

export function LibraryMetadata({ library, userId, includeType = true }: { library: Library; userId: number; includeType?: boolean }) {
  const visibility = library.visibility ? visibilities[library.visibility] : undefined
  const scope = library.departmentName || (library.departmentId != null ? '部门 #' + library.departmentId : '')
  const owner = library.ownerId === userId ? '负责人为本人' : library.ownerId != null ? '负责人 #' + library.ownerId : ''
  const items = [includeType ? groupOf(library).title : '', scope, visibility, owner].filter(Boolean)
  return items.length > 0 && <small className="library-metadata">{items.join(' · ')}</small>
}

function CreatePersonalLibrary({ onClose, onCreated }: { onClose: () => void; onCreated: (id: number) => void }) {
  const cache = useQueryClient()
  const [name, setName] = useState('')
  const [description, setDescription] = useState('')
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const nameErrorId = useId()
  const validation = libraryNameError(name)
  const invalidName = name.length > 0 && !!validation
  const operation = useRef<AbortController>(null)

  useEffect(() => () => operation.current?.abort(), [])

  async function create(event: FormEvent) {
    event.preventDefault()
    if (validation || operation.current) return
    const controller = new AbortController()
    operation.current = controller
    const { signal } = controller
    setError('')
    setPending(true)
    try {
      if (!permitsPersonal(await client.libraryCreationOptions(signal))) throw new Error('当前账号的个人建库权限不可用。')
      const result = await client.createPersonalLibrary(name.trim(), description.trim(), signal)
      if (!Number.isSafeInteger(result?.id) || result.id <= 0) throw new Error('服务器未返回有效库编号。请先核对列表。')
      signal.throwIfAborted()
      void cache.invalidateQueries({ queryKey: ['libraries'] })
      onCreated(result.id)
    } catch (failure) {
      if (!signal.aborted) {
        setError(problem(failure))
        void cache.invalidateQueries({ queryKey: ['libraries'] })
        void cache.invalidateQueries({ queryKey: creationKey })
      }
    } finally {
      operation.current = null
      if (!signal.aborted) setPending(false)
    }
  }

  return <Modal title="新建个人库" className="info-modal" onClose={() => { if (!operation.current) onClose() }}>
    <div className="panel-body">
      <form className="note-editor" onSubmit={event => void create(event)}>
        <p className="updated">个人库默认仅本人可见。</p>
        <label>名称<input required value={name} onChange={event => setName(event.target.value)} disabled={pending}
          aria-invalid={invalidName} aria-describedby={invalidName ? nameErrorId : undefined} /></label>
        {invalidName && <div id={nameErrorId}><Feedback error={validation} /></div>}
        <label>描述<textarea rows={3} maxLength={1000} value={description} onChange={event => setDescription(event.target.value)} disabled={pending} /></label>
        {error && <Feedback error={error} />}
        <div className="contribution-actions">
          <button type="submit" className="primary-button" disabled={!!validation || pending}>{pending ? '正在创建…' : '创建个人库'}</button>
          <button type="button" className="back-link" onClick={onClose} disabled={pending}>取消</button>
        </div>
      </form>
    </div>
  </Modal>
}

export function LibraryDirectory({ libraries, userId, status, onSelect }: {
  libraries: Library[]; userId: number; status: ReactNode; onSelect: (id: number) => void
}) {
  const [creating, setCreating] = useState(false)
  const options = useQuery({
    queryKey: creationKey, queryFn: ({ signal }) => client.libraryCreationOptions(signal),
  })
  return <>
    {status}
    {!options.isError && permitsPersonal(options.data) &&
      <button type="button" className="primary-button" onClick={() => setCreating(true)}><Plus size={17} />新建个人库</button>}
    {groups.map(group => {
      const choices = libraries.filter(library => groupOf(library).type === group.type)
      return choices.length > 0 && <section className="library-group" key={group.type} aria-label={group.title}>
        <h3>{group.title}</h3>
        {choices.map(item => <button type="button" key={item.id} className="panel-row" onClick={() => onSelect(item.id)}>
          <BookOpen size={20} /><span className="tile-copy">
            <strong>{item.name}</strong><small>{item.state === 'ARCHIVED' ? '已归档' : item.description || '查看资料'}</small>
            <LibraryMetadata library={item} userId={userId} includeType={false} />
          </span><ArrowRight size={17} />
        </button>)}
      </section>
    })}
    {creating && <CreatePersonalLibrary onClose={() => setCreating(false)} onCreated={id => { setCreating(false); onSelect(id) }} />}
  </>
}

