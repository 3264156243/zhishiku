import { useEffect, useRef, useState } from 'react'
import { client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import { accessPermissionLabel } from './data/access'
import type { AccessTarget } from './data/types'
import { Feedback, Modal } from './WorkspaceParts'

const supported = ['READ', 'EDIT', 'DOWNLOAD']

function failureText(failure: unknown, code: string) {
  return code ? problem(failure).split(code).join('［访问码］') : problem(failure)
}

export function AccessRequestForm({ onClose, onSubmitted, onExisting, editLibraryId }: {
  onClose: () => void; onSubmitted: () => void; onExisting: () => void
  editLibraryId?: number
}) {
  const [code, setCode] = useState('')
  const [target, setTarget] = useState<AccessTarget>()
  const [extras, setExtras] = useState<string[]>([])
  const [duration, setDuration] = useState('1')
  const [reason, setReason] = useState('')
  const [pending, setPending] = useState(false)
  const [existing, setExisting] = useState(false)
  const [error, setError] = useState('')
  const operation = useRef<AbortController>(null)
  const codeField = useRef<HTMLInputElement>(null)
  const reasonField = useRef<HTMLTextAreaElement>(null)

  const term = code.trim()
  const days = Number(duration)
  const maxDays = target ? Math.min(target.maxDurationDays, 30) : 0
  const choices = target ? supported.filter(permission => target.permissions.includes(permission) &&
    (editLibraryId == null || permission !== 'DOWNLOAD')) : []

  useEffect(() => () => operation.current?.abort(), [])
  useEffect(() => {
    if (target) reasonField.current?.focus()
    else codeField.current?.focus()
  }, [target])
  useEffect(() => {
    if (!target && !pending && error) codeField.current?.focus()
  }, [target, pending, error])

  function resetTarget() {
    setTarget(undefined)
    setExtras([])
    setExisting(false)
  }

  async function send() {
    if (!term || operation.current) return
    if (target && (!Number.isInteger(days) || days < 1 || days > maxDays || !reason.trim())) {
      setError('请填写申请理由，并选择有效的申请期限。')
      return
    }
    const controller = new AbortController()
    operation.current = controller
    setPending(true)
    setError('')
    setExisting(false)
    const { signal } = controller
    try {
      if (!target) {
        const resolved = await client.resolveAccessRequest(term, signal)
        if (!Array.isArray(resolved?.permissions) || !resolved.permissions.includes('READ') ||
          typeof resolved.libraryName !== 'string' || !Number.isSafeInteger(resolved.libraryId) ||
          !Number.isInteger(resolved.maxDurationDays) || resolved.maxDurationDays < 1) {
          throw new Error('服务端未返回可申请的阅读权限或期限。')
        }
        if (editLibraryId != null && (resolved.libraryId !== editLibraryId || !resolved.permissions.includes('EDIT'))) {
          setCode('')
          throw new Error('请向所选知识库的负责人获取可申请编辑权限的访问码。')
        }
        setTarget(resolved)
        setDuration('1')
      } else {
        const permissions = choices.filter(permission => permission === 'READ' || editLibraryId != null || extras.includes(permission))
        await client.applyForAccess({ code: term, permissions, durationDays: days, reason: reason.trim() }, signal)
        signal.throwIfAborted()
        setCode('')
        onSubmitted()
      }
    } catch (failure) {
      if (signal.aborted) return
      if (denied(failure) || failure instanceof ApiError && failure.status === 400 && failure.message.includes('申请码格式无效')) {
        resetTarget()
        setCode('')
        setError('访问码无效或已失效，请向库负责人获取有效访问码。')
      } else {
        if (target && failure instanceof ApiError && failure.status === 409 && failure.message.includes('已有待处理申请')) setExisting(true)
        setError(failureText(failure, term))
      }
    } finally {
      operation.current = null
      if (!signal.aborted) setPending(false)
    }
  }

  const close = () => { if (!operation.current) onClose() }
  return <Modal title="申请临时访问" className="info-modal" onClose={close}>
    <div className="panel-body">
      <form className="note-editor" onSubmit={event => { event.preventDefault(); void send() }}>
        {!target ? <label>访问码
          <input ref={codeField} type="password" autoComplete="off" spellCheck={false} value={code}
            disabled={pending} required onChange={event => { setCode(event.target.value); setError('') }} />
        </label> : <>
          <div className="access-target">
            <strong>{target.libraryName}</strong>
            <button className="back-link" type="button" disabled={pending} onClick={() => {
              resetTarget()
              setCode('')
              setError('')
            }}>更换访问码</button>
          </div>
          <fieldset className="access-permissions">
            <legend>申请权限</legend>
            {choices.map(permission => <label key={permission}>
              <input type="checkbox" checked={permission === 'READ' || editLibraryId != null || extras.includes(permission)}
                disabled={pending || permission === 'READ' || editLibraryId != null} onChange={event => {
                  const enabled = event.currentTarget.checked
                  setExtras(previous => enabled ? [...previous, permission] : previous.filter(item => item !== permission))
                }} />
              {accessPermissionLabel(permission)}{(permission === 'READ' || editLibraryId != null) && '（必选）'}
            </label>)}
          </fieldset>
          <label>申请期限（天）
            <input type="number" min={1} max={maxDays} step={1} required value={duration} disabled={pending}
              onChange={event => setDuration(event.target.value)} />
            <small>可申请 1 至 {maxDays} 天</small>
          </label>
          <label>申请理由
            <textarea ref={reasonField} rows={3} maxLength={500} required value={reason} disabled={pending}
              onChange={event => setReason(event.target.value)} />
          </label>
        </>}
        {error && <Feedback error={error} />}
        <div className="contribution-actions">
          {existing ? <button type="button" className="primary-button" onClick={onExisting}>{editLibraryId == null ? '查看我的访问申请' : '返回入库'}</button>
            : <button className="primary-button" type="submit" disabled={pending || !term || !!target && !reason.trim()}>
              {pending ? '正在处理…' : target ? '提交申请' : '核对访问码'}
            </button>}
          <button type="button" className="back-link" disabled={pending} onClick={close}>取消</button>
        </div>
      </form>
    </div>
  </Modal>
}

