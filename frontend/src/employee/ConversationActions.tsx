import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Archive, ArrowLeft, Download, Pencil, RotateCcw, Trash2 } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import { activeGeneration, detailKey, generationsKey } from './data/generations'
import { ApiError } from './data/protocol'
import { Feedback, Modal } from './WorkspaceParts'
import './ConversationActions.css'

interface Rename { title: string; original: string; version: number; state: string }

export function ConversationActions({ id, localBusy, hasDraft, onClose, onDeleted, onDirtyChange, onBusyChange }: {
  id: number; localBusy: boolean; hasDraft: boolean; onClose: () => void; onDeleted: (id: number) => void
  onDirtyChange: (dirty: boolean) => void; onBusyChange: (busy: boolean) => void
}) {
  const cache = useQueryClient()
  const [mode, setMode] = useState<'menu' | 'rename' | 'delete'>('menu')
  const [rename, setRename] = useState<Rename>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [status, setStatus] = useState('')
  const operation = useRef<AbortController>(undefined)
  const renameField = useRef<HTMLInputElement>(null)
  const firstAction = useRef<HTMLButtonElement>(null)
  const deleteCancel = useRef<HTMLButtonElement>(null)
  const queryKey = ['employee-conversation-management', id] as const
  const state = useQuery({
    queryKey,
    queryFn: async ({ signal }) => {
      const deadline = AbortSignal.any([signal, AbortSignal.timeout(8000)])
      const [detail, records] = await Promise.all([client.getConversation(id, deadline), client.generations(id, deadline)])
      return { detail, records }
    },
    retry: false, gcTime: 0, refetchOnMount: 'always', refetchInterval: 5000,
  })
  const verified = !state.isError && state.isFetchedAfterMount ? state.data : undefined
  const conversation = verified?.detail.conversation
  const generating = localBusy || !!verified?.records.some(activeGeneration)
  const dirty = !!rename && rename.title !== rename.original
  const conflict = !!rename && !!conversation && rename.version !== conversation.version
  const name = rename?.title.trim() ?? ''
  const validName = !!name && [...name].length <= 100 && ![...name].some(character => /[\u0000-\u001f\u007f-\u009f]/u.test(character))

  useEffect(() => () => operation.current?.abort(), [])
  useEffect(() => {
    if (mode === 'rename') { renameField.current?.focus(); renameField.current?.select() }
    else if (mode === 'delete') deleteCancel.current?.focus()
    else firstAction.current?.focus()
  }, [mode])
  useEffect(() => { onDirtyChange(dirty); return () => onDirtyChange(false) }, [dirty, onDirtyChange])
  useEffect(() => { onBusyChange(busy); return () => onBusyChange(false) }, [busy, onBusyChange])
  useEffect(() => {
    if (state.isError && state.error instanceof ApiError && [401, 403, 404].includes(state.error.status)) {
      setRename(undefined); setMode('menu'); setStatus('')
    }
  }, [state.isError, state.error])
  useEffect(() => {
    if (!dirty) return
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = '' }
    window.addEventListener('beforeunload', warn)
    return () => window.removeEventListener('beforeunload', warn)
  }, [dirty])

  function close() {
    if (busy || dirty && !window.confirm('会话名称尚未保存，确定放弃修改？')) return
    onClose()
  }
  function back() {
    if (busy || dirty && !window.confirm('会话名称尚未保存，确定放弃修改？')) return
    setMode('menu'); setRename(undefined); setError(''); setStatus('')
  }
  async function reload(discard = false) {
    if (discard && dirty && !window.confirm('加载最新会话将放弃未保存的名称，确定继续？')) return
    if (discard) { setRename(undefined); setMode('menu') }
    setError(''); setStatus('')
    await state.refetch()
  }
  async function refresh() {
    await Promise.all([
      cache.invalidateQueries({ queryKey: ['conversations'] }),
      cache.invalidateQueries({ queryKey: detailKey(id), exact: true }),
      cache.invalidateQueries({ queryKey: generationsKey(id), exact: true }),
      cache.invalidateQueries({ queryKey }),
    ])
  }
  async function perform(action: 'rename' | 'archive' | 'export' | 'delete') {
    if (!conversation || !verified || busy || operation.current || generating || action === 'rename' && (!rename || conflict || !validName)) return
    const controller = new AbortController()
    operation.current = controller; setBusy(true); setError(''); setStatus('')
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(12000)])
    try {
      if (action === 'export') {
        const blob = await client.exportConversation(id, conversation.version, signal)
        signal.throwIfAborted()
        const url = URL.createObjectURL(blob)
        try {
          const anchor = document.createElement('a')
          anchor.href = url; anchor.download = `会话-${id}.md`; anchor.click()
        } finally { setTimeout(() => URL.revokeObjectURL(url), 1000) }
        setStatus('已导出 Markdown，不含未发送草稿。')
      } else if (action === 'delete') {
        await client.deleteConversation(id, signal)
        signal.throwIfAborted()
        await cache.cancelQueries({ queryKey: detailKey(id), exact: true })
        await cache.cancelQueries({ queryKey: generationsKey(id), exact: true })
        cache.removeQueries({ queryKey: detailKey(id), exact: true })
        cache.removeQueries({ queryKey: generationsKey(id), exact: true })
        cache.removeQueries({ queryKey: ['employee-answer-feedback', id] })
        onDeleted(id)
        void cache.invalidateQueries({ queryKey: ['conversations'] })
        return
      } else {
        const title = action === 'rename' ? name : conversation.title
        const nextState = action === 'archive' ? conversation.state === 'ACTIVE' ? 'ARCHIVED' : 'ACTIVE' : rename!.state
        const version = action === 'rename' ? rename!.version : conversation.version
        await client.updateConversation(id, { version, title, state: nextState }, signal)
        signal.throwIfAborted()
        setRename(undefined); setMode('menu')
        await refresh()
        setStatus(action === 'rename' ? '会话名称已更新。' : nextState === 'ARCHIVED'
          ? '会话已归档，可随时恢复。未发送草稿仍保留。' : '会话已恢复，可继续提问。')
      }
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure) + ' 请核对最新会话状态后再试。')
        await refresh()
      }
    } finally {
      operation.current = undefined
      if (!controller.signal.aborted) setBusy(false)
    }
  }

  return <Modal className="conversation-actions-panel" title="会话管理" onClose={close}>
    <div className="conversation-actions-body">
      {state.isError ? <Feedback error={'会话暂不可核验，旧内容已隐藏。' + problem(state.error)} retry={() => void reload()} />
        : !conversation ? <Feedback loading="正在核对会话权限与生成状态…" /> : <>
          <p className="conversation-managed-title">{conversation.title}</p>
          <p className="conversation-managed-hint">{conversation.state === 'ARCHIVED' ? '已归档 · 内容只读，可恢复' : '进行中的会话'}
            {conversation.apiManaged && ' · 后续提问需使用创建此会话的 API 凭据'}</p>
          {generating && <p className="conversation-managed-hint" role="status">回答尚在生成或等待确认，请先完成核对，再管理此会话。</p>}
          {mode === 'menu' ? <div className="conversation-action-list">
            <button ref={firstAction} type="button" disabled={busy || generating} onClick={() => {
              setRename({ title: conversation.title, original: conversation.title, version: conversation.version, state: conversation.state })
              setMode('rename'); setError(''); setStatus('')
            }}><Pencil size={18} /><span>重命名</span></button>
            <button type="button" disabled={busy || generating} onClick={() => void perform('archive')}>
              {conversation.state === 'ACTIVE' ? <Archive size={18} /> : <RotateCcw size={18} />}<span>{conversation.state === 'ACTIVE' ? '归档会话' : '恢复会话'}</span></button>
            <button type="button" disabled={busy || generating} onClick={() => void perform('export')}><Download size={18} /><span>导出 Markdown</span></button>
            <button type="button" className="conversation-delete-action" disabled={busy || generating} onClick={() => { setMode('delete'); setError(''); setStatus('') }}><Trash2 size={18} /><span>删除会话</span></button>
          </div> : mode === 'rename' ? <form onSubmit={event => { event.preventDefault(); void perform('rename') }}>
            <label className="conversation-rename-field">会话名称
              <input ref={renameField} aria-label="会话名称" value={rename?.title ?? ''} maxLength={200} disabled={busy}
                onChange={event => { setRename(value => value && ({ ...value, title: event.target.value })); setError(''); setStatus('') }} />
            </label>
            <p className="conversation-managed-hint">1至100个字符，不含控制字符。输入中的问题不会改变。</p>
            {conflict && <Feedback error="会话已在其他窗口更新，当前名称草稿已保留，请加载最新会话后再修改。" />}
            {conflict && <button type="button" className="back-link" disabled={busy} onClick={() => void reload(true)}>加载最新会话</button>}
            <div className="conversation-action-footer">
              <button type="submit" className="primary-button" disabled={busy || generating || conflict || !validName}>保存名称</button>
              <button type="button" className="back-link" disabled={busy} onClick={back}><ArrowLeft size={16} />返回操作</button>
            </div>
          </form> : <>
            <p className="conversation-delete-warning">会话及全部消息、引用和评价记录将删除，无法恢复。</p>
            {hasDraft && <p className="conversation-delete-warning">此会话还有未发送的内容，确认删除会一并清除。</p>}
            <div className="conversation-action-footer">
              <button type="button" className="conversation-delete-confirm" disabled={busy || generating} onClick={() => void perform('delete')}>确认删除</button>
              <button ref={deleteCancel} type="button" className="back-link" disabled={busy} onClick={back}>取消删除</button>
            </div>
          </>}
          {error && <Feedback error={error} retry={() => void reload()} />}
          {status && <p className="updated" role="status">{status}</p>}
          {busy && <Feedback loading="正在处理会话操作…" />}
          <p className="conversation-managed-hint conversation-export-hint">导出按当前权限提供已保存内容，不含草稿；来源链接仍需登录。</p>
        </>}
    </div>
  </Modal>
}
