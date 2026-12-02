import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { MessageSquare } from 'lucide-react'
import { aborted, problem, workspaceApi } from './data/api'
import { ApiError } from './data/protocol'
import { Feedback, Modal } from './WorkspaceParts'
import './AnswerFeedback.css'

interface Rating {
  turnId: number; version: number; state: 'EMPTY' | 'ACTIVE' | 'WITHDRAWN'
  rating: 'HELPFUL' | 'NOT_HELPFUL' | null; issue: string | null; comment: string; updatedAt: string | null
}
interface Detail { conversationVersion: number; current: Rating; history: Rating[]; nextBefore: number | null }
interface Draft { version: number; conversationVersion: number; rating: Rating['rating']; issue: string | null; comment: string }
const issues = [
  ['INCORRECT', '回答有误'], ['OUTDATED', '资料过期'], ['INCOMPLETE', '内容不完整'],
  ['IRRELEVANT', '与问题无关'], ['NO_EVIDENCE', '缺少证据'], ['OTHER', '其他问题'],
] as const
const ratingLabel = (rating: Rating) => rating.state === 'WITHDRAWN' ? '已撤回' : rating.rating === 'HELPFUL' ? '有帮助' : '需改进'

export function AnswerFeedback({ conversation, turn, available, readOnly, verified = true }: {
  conversation: number; turn: number; available: boolean; readOnly: boolean; verified?: boolean
}) {
  const [open, setOpen] = useState(false)
  useEffect(() => { if (!available) setOpen(false) }, [available])
  if (!available) return null
  return <div className="answer-feedback-entry">
    <button type="button" className="back-link" aria-label="评价此回答" aria-expanded={open} disabled={!verified} onClick={() => setOpen(true)}><MessageSquare size={15} />评价回答</button>
    {open && <FeedbackPanel key={`${conversation}:${turn}`} conversation={conversation} turn={turn} sourceVerified={verified} readOnly={readOnly} close={() => setOpen(false)} />}
  </div>
}

function FeedbackPanel({ conversation, turn, readOnly, sourceVerified, close }: {
  conversation: number; turn: number; readOnly: boolean; sourceVerified: boolean; close: () => void
}) {
  const cache = useQueryClient()
  const [before, setBefore] = useState<number>()
  const [draft, setDraft] = useState<Draft>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [status, setStatus] = useState('')
  const operation = useRef<AbortController>(undefined)
  const reverifyAfter = useRef<number>(undefined)
  const endpoint = `/conversations/${conversation}/turns/${turn}/feedback`
  const key = ['employee-answer-feedback', conversation, turn] as const
  const detail = useQuery({
    queryKey: [...key, before],
    queryFn: ({ signal }) => workspaceApi<Detail>(endpoint + (before == null ? '' : `?before=${before}`), {
      signal: AbortSignal.any([signal, AbortSignal.timeout(8000)]),
    }),
    enabled: sourceVerified, retry: false, gcTime: 0, refetchInterval: sourceVerified ? 5000 : false, refetchOnMount: 'always',
  })
  if (!sourceVerified) reverifyAfter.current = detail.dataUpdatedAt
  useEffect(() => () => operation.current?.abort(), [])
  useEffect(() => {
    if (!sourceVerified) { operation.current?.abort(); setBusy(false) }
  }, [sourceVerified])
  useEffect(() => {
    if (!detail.isError) return
    if (detail.error instanceof ApiError && [401, 403, 404, 409].includes(detail.error.status)) setDraft(undefined)
    setError(''); setStatus('')
  }, [detail.isError, detail.error])
  const verified = sourceVerified && !detail.isError && detail.isFetchedAfterMount &&
    (reverifyAfter.current == null || detail.dataUpdatedAt > reverifyAfter.current) ? detail.data : undefined
  const current = verified?.current
  const value = current && verified ? draft ?? { ...current, conversationVersion: verified.conversationVersion } : undefined
  const conflict = !!(draft && current && verified &&
    (draft.version !== current.version || draft.conversationVersion !== verified.conversationVersion))
  const length = [...(value?.comment ?? '')].length
  function edit(change: Partial<Draft>) {
    if (!value || readOnly || busy) return
    setDraft({ ...value, ...change }); setStatus('')
  }
  function requestClose() {
    if (busy) return
    if (draft && !window.confirm('反馈修改尚未保存，确定放弃并关闭？')) return
    close()
  }
  async function refresh() {
    if (draft && !window.confirm('加载最新反馈将放弃当前未保存的修改，确定继续？')) return
    setDraft(undefined); setError(''); setStatus(''); setBefore(undefined)
    await cache.invalidateQueries({ queryKey: key })
  }
  async function save(withdraw = false) {
    if (!current || !verified || !value || operation.current || readOnly || conflict) return
    if (!withdraw && (!value.rating || length > 2000 || value.rating === 'NOT_HELPFUL' && !value.comment.trim())) return
    if (withdraw && !window.confirm('撤回这条反馈？变更记录会保留，你可以重新评价。')) return
    const controller = new AbortController(); operation.current = controller; setBusy(true); setError(''); setStatus('')
    try {
      const body = withdraw
        ? { conversationVersion: verified.conversationVersion, version: current.version }
        : { conversationVersion: value.conversationVersion, version: value.version, rating: value.rating,
          issue: value.rating === 'HELPFUL' ? 'NONE' : value.issue ?? 'OTHER', comment: value.comment }
      await workspaceApi<Rating>(endpoint + (withdraw ? '/withdraw' : ''), {
        method: withdraw ? 'POST' : 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
        signal: AbortSignal.any([controller.signal, AbortSignal.timeout(10000)]),
      })
      setDraft(undefined); setBefore(undefined)
      await cache.invalidateQueries({ queryKey: key })
      setStatus(withdraw ? '反馈已撤回' : '反馈已保存')
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure))
        // Keep an uncertain submission's draft; a fresh GET confirms the saved version or conflict.
        await detail.refetch()
      }
    } finally { operation.current = undefined; if (!controller.signal.aborted) setBusy(false) }
  }
  return <Modal className="answer-feedback-panel" title="回答评价" onClose={requestClose}>
    <div className="answer-feedback-body">
      <p className="answer-feedback-hint">评价仅本人可见，与这条回答关联，可修改或撤回。</p>
      {!sourceVerified ? <Feedback error="会话权限暂不可核验，反馈内容已隐藏。请先恢复会话读取。" />
        : detail.isError ? <Feedback error="反馈暂不可核验，旧记录与草稿已隐藏，恢复核验后可继续。" retry={() => void detail.refetch()} />
        : !value || !verified ? <Feedback loading="正在核对回答权限与反馈记录…" /> : <>
          {current?.state !== 'EMPTY' && <p className="answer-feedback-state">当前评价：{ratingLabel(current!)} · 版本 {current!.version}</p>}
          {readOnly && <p className="answer-feedback-hint">当前会话只读，评价记录可查看。</p>}
          <form onSubmit={event => { event.preventDefault(); void save() }}>
            <fieldset disabled={readOnly || busy}>
              <legend>这条回答是否有帮助？</legend>
              <div className="answer-feedback-ratings">
                {([['HELPFUL', '有帮助'], ['NOT_HELPFUL', '需改进']] as const).map(([rating, label]) => <label key={rating}>
                  <input type="radio" name={`rating-${turn}`} value={rating} checked={value.rating === rating}
                    onChange={() => edit({ rating, issue: rating === 'HELPFUL' ? 'NONE' : 'OTHER' })} />{label}
                </label>)}
              </div>
              {value.rating === 'NOT_HELPFUL' && <label className="answer-feedback-field">问题类型
                <select aria-label="反馈问题类型" value={value.issue ?? 'OTHER'} onChange={event => edit({ issue: event.target.value })}>
                  {issues.map(([code, label]) => <option key={code} value={code}>{label}</option>)}
                </select>
              </label>}
              <label className="answer-feedback-field">反馈说明{value.rating === 'NOT_HELPFUL' ? '（必填）' : '（选填）'}
                <textarea aria-label="反馈说明" rows={4} maxLength={4000} required={value.rating === 'NOT_HELPFUL'} value={value.comment}
                  onChange={event => edit({ comment: event.target.value })} placeholder="说明具体问题或改进建议，最多2000字" />
              </label>
              <p className={length > 2000 ? 'answer-feedback-count error-row' : 'answer-feedback-count'}>{length}/2000字</p>
            </fieldset>
            {conflict && <div className="error-row" role="alert"><span>反馈或会话已更新，请加载最新记录后再修改。</span><button type="button" disabled={busy} onClick={() => void refresh()}>加载最新反馈</button></div>}
            {error && <Feedback error={error} retry={() => void detail.refetch()} />}
            {status && <p className="updated" role="status">{status}</p>}
            <div className="answer-feedback-actions">
              <button type="submit" className="primary-button" aria-label="提交回答反馈" disabled={readOnly || busy || conflict || !value.rating || length > 2000 || value.rating === 'NOT_HELPFUL' && !value.comment.trim()}>{busy ? '正在保存…' : '保存评价'}</button>
              {current?.state === 'ACTIVE' && <button type="button" className="back-link" disabled={readOnly || busy || conflict} onClick={() => void save(true)}>撤回反馈</button>}
              {draft && <button type="button" className="back-link" disabled={busy} onClick={() => { setDraft(undefined); setError(''); setStatus('') }}>放弃反馈修改</button>}
            </div>
          </form>
          <details className="answer-feedback-history"><summary>评价变更记录</summary>
            {!verified.history.length ? <p className="empty">暂无变更记录。</p> : <ol>
              {verified.history.map(row => <li key={row.version}><p>{ratingLabel(row)} · 版本 {row.version} · {row.updatedAt ? new Date(row.updatedAt).toLocaleString('zh-CN') : ''}</p>
                {row.comment && <p className="answer-feedback-comment">{row.comment}</p>}</li>)}
            </ol>}
            {(before != null || verified.nextBefore != null) && <div className="pager">
              <button type="button" className="back-link" disabled={busy || before == null} onClick={() => setBefore(undefined)}>最新记录</button>
              <button type="button" className="back-link" disabled={busy || verified.nextBefore == null} onClick={() => setBefore(verified.nextBefore!)}>较早记录</button>
            </div>}
          </details>
        </>}
    </div>
  </Modal>
}
