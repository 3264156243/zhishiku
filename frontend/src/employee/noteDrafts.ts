export type NoteDraftData = { baseVersion: number; title: string; content: string }

type Entry = NoteDraftData & { accountId: number; noteId: number; savedAt: number }
const storageKey = 'zhixu-workspace-note-drafts-v1'
const lifetime = 2 * 60 * 60 * 1000
const limit = 8
let memory: Entry[] | undefined

function isEntry(value: unknown): value is Entry {
  if (!value || typeof value !== 'object') return false
  const entry = value as Partial<Entry>
  return Number.isSafeInteger(entry.accountId) && Number.isSafeInteger(entry.noteId)
    && typeof entry.baseVersion === 'number' && Number.isSafeInteger(entry.baseVersion) && entry.baseVersion >= 0
    && typeof entry.savedAt === 'number' && Number.isSafeInteger(entry.savedAt)
    && typeof entry.title === 'string' && entry.title.length <= 200
    && typeof entry.content === 'string' && entry.content.length <= 100000
}

function write(entries: Entry[]): boolean {
  memory = entries
  try {
    if (entries.length) sessionStorage.setItem(storageKey, JSON.stringify(entries))
    else sessionStorage.removeItem(storageKey)
    return true
  } catch {
    // Keep the current tab's in-memory copy and report the lost reload guarantee.
    try { sessionStorage.removeItem(storageKey) } catch { /* Storage may be disabled. */ }
    return false
  }
}

function activeEntries() {
  if (!memory) {
    try {
      const raw = sessionStorage.getItem(storageKey)
      const decoded: unknown = raw && raw.length <= 2400000 ? JSON.parse(raw) : []
      memory = Array.isArray(decoded) ? decoded.slice(0, limit).filter(isEntry) : []
    } catch {
      memory = []
    }
  }
  const now = Date.now()
  const active = memory.filter(entry => entry.savedAt <= now && now - entry.savedAt < lifetime)
  if (active.length !== memory.length) write(active)
  return active
}

export function readNoteDraft(accountId: number, noteId: number): NoteDraftData | undefined {
  const entry = activeEntries().find(item => item.accountId === accountId && item.noteId === noteId)
  return entry && { baseVersion: entry.baseVersion, title: entry.title, content: entry.content }
}

export function writeNoteDraft(accountId: number, noteId: number, data: NoteDraftData): boolean {
  const entry = { ...data, accountId, noteId, savedAt: Date.now() }
  if (!isEntry(entry)) return false
  const rest = activeEntries().filter(item => item.accountId !== accountId || item.noteId !== noteId)
  return write([entry, ...rest].slice(0, limit))
}

export function clearNoteDraft(accountId: number, noteId: number) {
  const entries = activeEntries()
  const other = entries.filter(item => item.accountId !== accountId || item.noteId !== noteId)
  if (other.length !== entries.length) write(other)
}

export function retainNoteDraftsForAccount(accountId: number) {
  const entries = activeEntries()
  const own = entries.filter(item => item.accountId === accountId)
  if (own.length !== entries.length) write(own)
}

export function clearNoteDrafts() {
  write([])
}
