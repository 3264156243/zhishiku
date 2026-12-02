import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { ArrowUpRight, NotebookPen } from 'lucide-react'
import { aborted, client, problem } from './data/api'
import { ApiError } from './data/protocol'
import { Feedback, Modal } from './WorkspaceParts'
import './AnswerNote.css'

export function AnswerNote({ conversation, turn, available, verified, onOpen }: {
  conversation: number; turn: number; available: boolean; verified: boolean; onOpen: (id: number) => void
}) {
  const [open, setOpen] = useState(false)
  useEffect(() => { if (!available) setOpen(false) }, [available])
  if (!available) return null
  return <div className="answer-note-entry">
    <button type="button" className="back-link" aria-label="保存此回答为笔记" aria-expanded={open} disabled={!verified}
      onClick={() => setOpen(true)}><NotebookPen size={15} />保存为笔记</button>
    {open && <SaveAnswerNote key={`${conversation}:${turn}`} conversation={conversation} turn={turn}
      verified={verified} onClose={() => setOpen(false)} onOpen={onOpen} />}
  </div>
}

function SaveAnswerNote({ conversation, turn, verified: sourceVerified, onClose, onOpen }: {
  conversation: number; turn: number; verified: boolean; onClose: () => void; onOpen: (id: number) => void
}) {
  const cache = useQueryClient()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [saved, setSaved] = useState<number>()
  const submittedVersion = useRef<number>(undefined)
  const operation = useRef<AbortController>(undefined)
  const reverifyAfter = useRef<number>(undefined)
  const detail = useQuery({
    queryKey: ['answer-note-confirmation', conversation, turn],
    queryFn: ({ signal }) => client.getConversation(conversation, AbortSignal.any([signal, AbortSignal.timeout(8000)])),
    enabled: sourceVerified, retry: false, gcTime: 0, refetchOnMount: 'always', refetchInterval: sourceVerified ? 5000 : false,
  })
  if (!sourceVerified) reverifyAfter.current = detail.dataUpdatedAt
  const checked = sourceVerified && !detail.isError && detail.isFetchedAfterMount &&
    (reverifyAfter.current == null || detail.dataUpdatedAt > reverifyAfter.current) ? detail.data : undefined
  const answer = checked?.turns.find(item => item.id === turn)
  const available = !!answer && !answer.evidence.some(item => item.unavailable)
  const hasCitations = !!answer?.evidence.length
  const versionConflict = submittedVersion.current != null && !!checked && submittedVersion.current !== checked.conversation.version
  useEffect(() => () => operation.current?.abort(), [])
  useEffect(() => {
    if (!sourceVerified) { operation.current?.abort(); setBusy(false) }
  }, [sourceVerified])
  useEffect(() => {
    if (detail.error instanceof ApiError && [401, 403, 404].includes(detail.error.status)) {
      setSaved(undefined); submittedVersion.current = undefined; setError('')
    }
  }, [detail.error])

  function close() { if (!busy) onClose() }
  async function save() {
    if (!available || !hasCitations || !checked || operation.current || busy || saved != null) return
    const version = submittedVersion.current ?? checked.conversation.version
    submittedVersion.current = version
    const controller = new AbortController(); operation.current = controller; setBusy(true); setError('')
    try {
      const result = await client.saveAnswerNote(conversation, turn, version,
        AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]))
      controller.signal.throwIfAborted()
      if (result.restricted) throw new Error('来源已变化，笔记当前受限。请重新核对来源。')
      setSaved(result.id)
      await cache.invalidateQueries({ queryKey: ['notes'] })
    } catch (failure) {
      if (!aborted(failure)) {
        setError(problem(failure))
        await detail.refetch()
      }
    } finally { operation.current = undefined; if (!controller.signal.aborted) setBusy(false) }
  }
  return <Modal className="answer-note-panel" title="保存回答为笔记" onClose={close}>
    <div className="answer-note-body">
      {!sourceVerified ? <Feedback error="会话权限暂不可核验，回答内容已隐藏。请先恢复会话读取。" />
        : detail.isError ? <Feedback error={'回答暂不可核验，旧内容已隐藏。' + problem(detail.error)} retry={() => void detail.refetch()} />
        : !checked ? <Feedback loading="正在核对回答与来源权限…" />
        : !available ? <Feedback error="回答或引用当前不可用，无法转存。请重新核对会话与资料。" /> : <>
          <p className="answer-note-question">{answer.question}</p>
          <p className="answer-note-hint">问题、完整回答、AI来源标记与引用版本会保存到本人笔记。来源权限或有效期变化后，派生笔记仍受限制。</p>
          <p className="answer-note-hint">同一条回答重复保存会返回原笔记，不覆盖已编辑的内容。当前创建新笔记，不追加到其他笔记。</p>
          {!hasCitations && <p className="answer-note-hint">这条回答没有知识库资料引用，暂不支持转存。可先查询有资料依据的回答。</p>}
          {error && <Feedback error={error} />}
          {saved != null ? <div className="answer-note-actions">
            <p className="updated" role="status">已保存到我的笔记。</p>
            <button type="button" className="primary-button" aria-label="打开已保存笔记" onClick={() => { onClose(); onOpen(saved) }}>打开笔记<ArrowUpRight size={16} /></button>
          </div> : <div className="answer-note-actions">
            <button type="button" className="primary-button" aria-label="确认保存回答为笔记" disabled={busy || !hasCitations}
              onClick={() => void save()}>{busy ? '正在保存…' : submittedVersion.current != null && error ? '核对并重试保存' : '确认保存'}</button>
            <button type="button" className="back-link" disabled={busy} onClick={close}>取消</button>
          </div>}
          {versionConflict && saved == null && <p className="answer-note-hint">会话版本已变化。重试沿用原提交版本；服务器若未保存会拒绝旧版本，请重新打开后核对。</p>}
          {busy && <Feedback loading="正在保存完整回答与受控来源…" />}
        </>}
    </div>
  </Modal>
}
