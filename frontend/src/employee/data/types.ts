export interface User {
  id: number
  username: string
  displayName: string
  systemRole: 'ADMIN' | 'USER'
  enabled: boolean
  mustChangePassword?: boolean
}

export interface Library {
  id: number
  name: string
  description?: string
  state: 'ACTIVE' | 'ARCHIVED'
  memberRole?: string
  permissions?: string[]
  publishMode?: string
  libraryType?: string
  ownerId?: number
  departmentId?: number | null
  departmentName?: string | null
  visibility?: string
}

export interface DocumentSummary {
  id: number
  libraryId: number
  title: string
  filename: string
  status: string
  parseState?: string
  restricted?: boolean
  authorId?: number
}

export interface SourceDocument extends DocumentSummary {
  originalRestricted?: boolean
  authorId: number
  byteSize: number
  content?: string
  contentRevision?: number
  version: number
  mediaType?: string
  locationsJson?: string
  noteSubmission?: boolean
}

export interface Note {
  masked?: boolean
  archiveRestricted?: boolean
  id: number
  title: string
  content: string
  version: number
  restricted?: boolean
  updatedAt?: string
  origin?: string
  writingBound?: boolean
}

export type NoteGroupKind = 'FOLDER' | 'TAG'
export type NoteGroup = { id: number; name: string; kind: NoteGroupKind; version: number }
export type NoteOrganization = { version: number; folderId: number | null; tagIds: number[] }
export type NoteSearch = { q: string; folderId?: number; tagId?: number }

export interface NoteAttachment {
  id: number
  documentId: number | null
  revision: number | null
  title: string | null
  filename: string | null
  byteSize: number | null
  canDownload: boolean
  available: boolean
}

export interface NoteAttachments {
  version: number
  attachments: NoteAttachment[]
}

export type NoteExportFormat = 'md' | 'zip'

export type NoteWritingOperation = 'SUMMARIZE' | 'EXPAND' | 'REPHRASE' | 'TRANSLATE'
export type NoteWritingLanguage = 'zh-CN' | 'en' | 'ja' | 'ko' | 'fr' | 'de' | 'es'
export type NoteWritingRange = { version: number; startUtf16: number; endUtf16: number }
export type NoteWritingRequest = NoteWritingRange & {
  operation: NoteWritingOperation
  targetLanguage?: NoteWritingLanguage
}
export type NoteWritingReferenceKey = { documentId: number; version: number }
export type NoteWritingReference = NoteWritingReferenceKey & { title: string; excerpt: string }
export type NoteWritingGenerateRequest = NoteWritingRequest & { references?: NoteWritingReferenceKey[] }
export type NoteWritingPreview = NoteWritingRange & { candidateId: string; result: string; expiresAt: string }

export interface NoteOrigin {
  noteId: number
  conversationId: number
  turnId: number
  libraryId: number
  engine: string
  strategy: string
  generatedAt: string
  savedAt: string
  restricted: boolean
  evidence: (Evidence & { version: number | null; snippet?: string | null })[]
}

export interface CitationLocation {
  kind: 'BODY' | 'SEGMENT'
  contentRevision: number
  segmentIndex: number | null
  start: number
  end: number
  page: number | null
  sheet: string | null
  cell: string | null
  label: string
}

export interface Evidence {
  documentId: number | null
  title: string | null
  unavailable: boolean
  location: CitationLocation | null
  timing?: {
    retrievedAt: string
    effectiveFrom: string | null
    expiresAt: string | null
    metadataUpdatedAt: string | null
  } | null
}

export interface Turn {
  id: number
  question: string
  answer: string
  strategy: string
  engine: string
  prompt?: { source: string; revision: number | null }
  evidence: Evidence[]
  evidenceAssessment?: { state: string }
}

export interface Conversation {
  id: number
  title: string
  libraryId: number
  scopeLibraries: number[] | null
  version: number
  state: string
  apiManaged: boolean
}

export interface ConversationDetail {
  conversation: Conversation
  turns: Turn[]
}

export interface SendRequest {
  version: number
  requestId: string
  question: string
}

export interface GenerationRecord {
  id: number
  requestKey: string
  state: string
  turnId: number | null
  reason: string | null
}

export interface SearchResult {
  id: number
  title: string
  libraryId: number
  filename: string
  fileType?: string
  snippet?: string
  version: number
}

export type SearchMode = 'fulltext' | 'exact' | 'semantic' | 'hybrid'
export interface SearchSuggestion { query: string; kind?: 'TITLE' | 'SIMILAR_TITLE' }

export interface SearchPage {
  items: SearchResult[]
  total: number
  page: number
  pageSize: number
  engine: string
  requestedMode?: SearchMode
  effectiveMode?: SearchMode
  fallbackReason?: string | null
  strategy?: string
  model?: string | null
  vectorAttempted?: boolean
  asOf?: string
  resolvedLibraries?: number[]
  matches?: Record<string, 'KEYWORD' | 'SEMANTIC' | 'BOTH'>
  rerank?: { requested: boolean; attempted: boolean; applied: boolean; reason: string; model?: string | null; strategy: string }
}

export interface CatalogFilter {
  folderId?: number
  tagId?: number
}

export interface Folder {
  id: number
  parentId: number | null
  name: string
}

export interface Tag {
  id: number
  name: string
}

export interface SearchFilters extends CatalogFilter {
  fileType?: string
  authorId?: number
  from?: string
  until?: string
  sort?: 'relevance' | 'updated-desc' | 'updated-asc'
}

export interface SearchInput extends SearchFilters {
  q: string
  page: number
  libraryIds: number[]
  mode?: SearchMode
  rerank?: boolean
  statisticsRequestId?: string
}

export interface SearchCapabilities {
  engine: string
  fulltext: boolean
  maxQueryCodePoints: number
  maxPageSize: number
}

export interface SearchHistory {
  id: number
  query: string
  mode: string
  libraryId?: number | null
  libraryIds?: number[]
  libraryName?: string | null
  libraryNames?: string[]
  scopeUnavailable: boolean
}

export interface NoteRevision {
  version: number
  title: string
  createdAt: string
}

export interface NoteSubmission {
  documentId: number
  libraryId: number
  libraryName: string
  noteVersion: number
  status: string
  submittedAt: string
  reviewReason?: string | null
}

export interface NoteSubmissionTarget {
  id: number
  name: string
  canSubmit: boolean
  canRequestEdit: boolean
}

export interface Citation {
  document: SourceDocument
  location: CitationLocation | null
}

export interface Favorite {
  documentId: number
  title: string
  libraryName: string
}

export interface Notice {
  key: string
  kind: string
  title: string
  detail: string
  documentId?: number | null
  mentionId?: number | null
  accessRequestId?: number | null
  read: boolean
}

export interface WorkspaceSignals {
  nextCursor?: string | null
  items: Notice[]
}

export interface CursorPage<T> {
  items: T[]
  nextBefore: number | null
}

export interface PersonalRequest {
  id: number
  libraryName: string
  requestedPermissions: string[]
  state: string
  expiresAt?: string | null
  comment?: string | null
  version?: number
  durationDays?: number
  reason?: string
  grantedPermissions?: string[]
  reviewerName?: string | null
  revocationComment?: string | null
  serverTime?: string
}

export interface AccessTarget {
  libraryId: number
  libraryName: string
  permissions: string[]
  maxDurationDays: number
}

export interface AccessApplication {
  code: string
  permissions: string[]
  durationDays: number
  reason: string
}

export interface PersonalReview {
  documentId: number
  revision: number
  title: string
  library: string
  state: string
  reason?: string | null
}

export interface ReviewGuidance {
  reviewers: string[]
  reason?: string | null
}

export interface UploadIdentity {
  filename: string
  byteSize: number
  sha256: string
}

export interface UploadSession extends UploadIdentity {
  id: string
  libraryId: number
  chunkSize: number
  chunkCount: number
  state: string
  documentId?: number | null
  expiresAt: string
  received: number[]
}

export interface ProcessingTask {
  id: number
  state: string
  attempts: number
  maxAttempts: number
  version: number
  errorMessage?: string | null
  nextAttemptAt?: string | null
  canRetry: boolean
}
