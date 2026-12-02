import { useEffect, useRef, useState } from 'react'
import { Download } from 'lucide-react'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note } from './data/types'

export function NoteExport({ note, enabled, onUnavailable }: {
  note: Note; enabled: boolean; onUnavailable: () => void
}) {
  const current = useRef<AbortController>(null)
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState<{ message: string; error?: boolean }>()

  useEffect(() => {
    setStatus(undefined)
    return () => current.current?.abort()
  }, [note.id, note.version, enabled])

  async function download() {
    if (!enabled || current.current) return
    const operation = new AbortController()
    const deadline = AbortSignal.timeout(12_000)
    current.current = operation
    setBusy(true)
    setStatus(undefined)
    try {
      const file = await client.exportNote(note.id, note.version, AbortSignal.any([operation.signal, deadline]))
      operation.signal.throwIfAborted()
      const url = URL.createObjectURL(file.blob)
      try {
        const anchor = document.createElement('a')
        anchor.href = url
        anchor.download = file.filename
        anchor.click()
      } finally {
        setTimeout(() => URL.revokeObjectURL(url), 1000)
      }
      setStatus({ message: '已开始下载 Markdown。' })
    } catch (error) {
      if (operation.signal.aborted || aborted(error)) return
      const changed = error instanceof ApiError && error.status === 409
      setStatus({ error: true, message: changed ? '保存版本已变化，请核对后重新导出。'
        : deadline.aborted ? '导出超时，请重试。' : problem(error) })
      if (changed || denied(error)) onUnavailable()
    } finally {
      current.current = null
      setBusy(false)
    }
  }

  return <>
    <button type="button" className="back-link" aria-label="导出 Markdown"
      disabled={!enabled || busy} title={!enabled ? '请先保存笔记并确认当前版本' : undefined} onClick={() => void download()}>
      <Download size={16} aria-hidden />{busy ? '正在导出…' : '导出 Markdown'}
    </button>
    {status && <small className="updated" role={status.error ? 'alert' : 'status'}>{status.message}</small>}
  </>
}
