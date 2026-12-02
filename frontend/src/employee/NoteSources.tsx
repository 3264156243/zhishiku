import { useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { ArrowUpRight, FileText } from 'lucide-react'
import { client, problem } from './data/api'
import { Feedback } from './WorkspaceParts'
import './NoteSources.css'

export type NoteCitation = (conversation: number, turn: number, index: number, document: number) => void

export function NoteSources({ id, verified, citation }: { id: number; verified: boolean; citation: NoteCitation }) {
  const [open, setOpen] = useState(false)
  const reverifyAfter = useRef<number>(undefined)
  const origin = useQuery({
    queryKey: ['employee-note-origin', id],
    queryFn: ({ signal }) => client.noteOrigin(id, AbortSignal.any([signal, AbortSignal.timeout(8000)])),
    enabled: verified && open, refetchInterval: verified && open ? 5000 : false,
    retry: false, gcTime: 0, refetchOnMount: 'always',
  })
  if (!verified || !open) reverifyAfter.current = origin.dataUpdatedAt
  const checked = verified && open && !origin.isError && origin.isFetchedAfterMount &&
    (reverifyAfter.current == null || origin.dataUpdatedAt > reverifyAfter.current)
  const value = checked ? origin.data : undefined
  return <details className="employee-note-sources" open={open} onToggle={event => setOpen(event.currentTarget.open)}>
    <summary>AI 来源与原文</summary>
    {open && (!verified ? <Feedback error="笔记权限暂不可核验，来源已隐藏。" />
      : origin.isError ? <Feedback error={'来源当前不可用，旧引用已隐藏。' + problem(origin.error)} retry={() => void origin.refetch()} />
      : !checked ? <Feedback loading="正在读取受控来源…" /> : !value ? <p>当前没有可用的问答来源记录。</p> : <>
        <p>{value.engine === 'mock-v1' ? '模拟回答' : 'AI 生成'} · {value.engine} · 生成于 <time dateTime={value.generatedAt}>{new Date(value.generatedAt).toLocaleString('zh-CN')}</time></p>
        <p>引用始终受来源权限、有效期和版本约束。打开原引用会重新核对权限及位置；原会话删除后可能无法回跳。</p>
        {!value.evidence.length ? <p>转存记录没有资料引用。</p> : <ul>{value.evidence.map((item, index) => <li key={index}>
          {item.unavailable || item.documentId == null ? <p>引用当前不可用，标题与内容已隐藏。</p> : <>
            <button type="button" className="back-link" aria-label={'核对笔记原引用：' + item.title}
              onClick={() => citation(value.conversationId, value.turnId, index, item.documentId!)}><FileText size={16} /><span>{item.title}</span><ArrowUpRight size={15} /></button>
            <p>引用版本 V{item.version ?? '未知'}{item.location?.label ? ' · ' + item.location.label : ''}</p>
            {item.snippet && <blockquote>{item.snippet}</blockquote>}
          </>}
        </li>)}</ul>}
      </>)}
  </details>
}
