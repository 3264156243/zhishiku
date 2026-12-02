import { useEffect, useRef, useState } from 'react'
import { Archive, Download } from 'lucide-react'
import { aborted, client, denied, problem } from './data/api'
import { ApiError } from './data/protocol'
import type { Note, NoteExportFormat } from './data/types'

export function saveNoteDownload({ blob, filename }: { blob: Blob; filename: string }) {
  const url = URL.createObjectURL(blob)
  try {
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = filename
    anchor.click()
  } finally {
    setTimeout(() => URL.revokeObjectURL(url), 1000)
  }
}

export function NoteExport({ note, enabled, onUnavailable, format = 'md', attachmentVersion }: {
  note: Note; enabled: boolean; onUnavailable: () => void; format?: NoteExportFormat; attachmentVersion?: number
}) {
  const current = useRef<AbortController>(null)
  const [busy, setBusy] = useState(false)
  const [status, setStatus] = useState<{ message: string; error?: boolean }>()
  const zip = format === 'zip'
  const label = zip ? '导出附件 ZIP' : '导出 Markdown'

  useEffect(() => {
    setStatus(undefined)
    return () => current.current?.abort()
  }, [note.id, note.version, enabled, format, attachmentVersion])

  async function download() {
    if (!enabled || current.current) return
    const operation = new AbortController()
    const deadline = AbortSignal.timeout(zip ? 45_000 : 12_000)
    current.current = operation
    setBusy(true)
    setStatus(undefined)
    try {
      const file = await client.exportNote(note.id, note.version, AbortSignal.any([operation.signal, deadline]), format, attachmentVersion)
      operation.signal.throwIfAborted()
      saveNoteDownload(file)
      setStatus({ message: zip ? '已开始下载 ZIP。' : '已开始下载 Markdown。' })
    } catch (error) {
      if (operation.signal.aborted || aborted(error)) return
      const changed = error instanceof ApiError && error.status === 409
      setStatus({ error: true, message: changed ? '笔记或附件已有变更，请核对后重新导出。'
        : deadline.aborted ? '导出超时，请重试。' : problem(error) })
      if (changed || denied(error)) onUnavailable()
    } finally {
      current.current = null
      setBusy(false)
    }
  }

  return <>
    <button type="button" className="back-link" aria-label={label}
      disabled={!enabled || busy} title={!enabled ? '请先保存笔记并确认当前版本' : undefined} onClick={() => void download()}>
      {zip ? <Archive size={16} aria-hidden /> : <Download size={16} aria-hidden />}
      {busy ? '正在导出…' : label}
    </button>
    {status && <small className="updated" role={status.error ? 'alert' : 'status'}>{status.message}</small>}
  </>
}
