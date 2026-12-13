import { useEffect, useRef, useState, type FormEvent } from 'react'
import {
  ApiError,
  requestCreateKnowledgeBase,
  requestDeleteKnowledgeBase,
  requestDeleteKnowledgeDocument,
  requestKnowledgeBases,
  requestKnowledgeDocuments,
  requestKnowledgeSearch,
  requestKnowledgeSource,
  requestRenameKnowledgeBase,
  requestReplaceKnowledgeDocument,
  requestRetryKnowledgeIngestion,
  requestUploadKnowledgeDocument,
  type KnowledgeBase,
  type KnowledgeDocument,
  type KnowledgeSearchHit,
} from '../api'

type SourceView = {
  documentId: string
  filename: string
  text: string
}

type KnowledgeWorkspaceProps = {
  accountGeneration?: number
  onUnauthorized?: (generation: number) => void
}

function friendlyError(caught: unknown): string {
  if (!(caught instanceof ApiError)) {
    return 'The knowledge request failed.'
  }
  switch (caught.code) {
    case 'invalid_filename':
      return 'Use a plain .txt, .md or .markdown filename without path separators.'
    case 'unsupported_file_type':
      return 'Only .txt, .md and .markdown documents are supported.'
    case 'file_too_large':
      return 'The document exceeds the 64 KiB file limit.'
    case 'account_storage_limit':
      return 'This account has reached its 1 MiB source-text limit.'
    case 'global_storage_limit':
      return 'The local knowledge store has reached its 256 MiB source-text limit.'
    case 'knowledge_base_limit':
    case 'global_knowledge_base_limit':
      return 'The knowledge base limit has been reached.'
    case 'document_limit':
    case 'global_document_limit':
      return 'The document limit has been reached.'
    case 'version_limit':
    case 'global_version_limit':
      return 'The document version limit has been reached.'
    case 'document_chunk_limit':
    case 'account_chunk_limit':
      return 'This knowledge base has reached its indexed chunk limit.'
    case 'ingestion_busy':
    case 'ingestion_in_progress':
      return 'Knowledge ingestion is busy. Retry after the current document finishes.'
    case 'ingestion_failed':
    case 'ingestion_interrupted':
      return 'Knowledge ingestion failed. Replace the file or retry ingestion.'
    case 'invalid_query':
      return 'Enter a search query of 1 to 2000 characters.'
    case 'invalid_utf8':
      return 'The document must be strict UTF-8 text.'
    case 'empty_file':
      return 'The document must contain non-whitespace text.'
    case 'invalid_name':
      return 'Knowledge base names must contain 1 to 200 printable characters.'
    case 'knowledge_not_found':
      return 'The knowledge resource no longer exists.'
    default:
      return 'The knowledge request was rejected.'
  }
}

export function KnowledgeWorkspace({
  accountGeneration = 0,
  onUnauthorized,
}: KnowledgeWorkspaceProps = {}) {
  const [bases, setBases] = useState<KnowledgeBase[]>([])
  const [activeId, setActiveId] = useState<string | null>(null)
  const [documents, setDocuments] = useState<KnowledgeDocument[]>([])
  const [source, setSource] = useState<SourceView | null>(null)
  const [newName, setNewName] = useState('')
  const [renameValue, setRenameValue] = useState('')
  const [renaming, setRenaming] = useState(false)
  const [loading, setLoading] = useState(true)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [searchQuery, setSearchQuery] = useState('')
  const [searchHits, setSearchHits] = useState<KnowledgeSearchHit[]>([])
  const [searching, setSearching] = useState(false)
  const [replacingDocumentId, setReplacingDocumentId] = useState<string | null>(null)
  const requestRef = useRef(0)
  const documentsRequestRef = useRef(0)
  const controllerRef = useRef<AbortController | null>(null)
  const fileInputRef = useRef<HTMLInputElement | null>(null)
  const replaceInputRef = useRef<HTMLInputElement | null>(null)

  const activeBase = bases.find((item) => item.id === activeId) ?? null

  function handleRequestError(caught: unknown) {
    if (caught instanceof ApiError && caught.status === 401 && onUnauthorized) {
      onUnauthorized(accountGeneration)
      return
    }
    setError(friendlyError(caught))
  }

  function requestSignal() {
    return controllerRef.current?.signal ?? new AbortController().signal
  }

  useEffect(() => {
    const controller = new AbortController()
    controllerRef.current = controller
    void loadBases()
    return () => controller.abort()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  const shouldPoll = documents.some(
    (document) =>
      document.status === 'UPLOADED' ||
      document.status === 'PROCESSING' ||
      document.versionStatus === 'UPLOADED' ||
      document.versionStatus === 'PROCESSING',
  )

  useEffect(() => {
    if (activeId === null || !shouldPoll) {
      return
    }
    const timer = window.setInterval(() => {
      void loadDocuments(activeId)
    }, 1_000)
    return () => window.clearInterval(timer)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [activeId, shouldPoll])

  async function loadBases(selectId?: string) {
    const requestId = requestRef.current + 1
    requestRef.current = requestId
    setLoading(true)
    try {
      const list = await requestKnowledgeBases(requestSignal())
      if (requestRef.current !== requestId) {
        return
      }
      setBases(list)
      const nextId =
        selectId ??
        (activeId && list.some((item) => item.id === activeId)
          ? activeId
          : (list[0]?.id ?? null))
      setActiveId(nextId)
      if (nextId) {
        await loadDocuments(nextId)
      } else {
        setDocuments([])
        setSource(null)
        setSearchHits([])
      }
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      if (requestRef.current === requestId) {
        setLoading(false)
      }
    }
  }

  async function loadDocuments(knowledgeBaseId: string) {
    const requestId = documentsRequestRef.current + 1
    documentsRequestRef.current = requestId
    try {
      const list = await requestKnowledgeDocuments(
        knowledgeBaseId,
        requestSignal(),
      )
      if (documentsRequestRef.current === requestId) {
        setDocuments(list)
        setSource((current) =>
          current && list.some((item) => item.id === current.documentId)
            ? current
            : null,
        )
      }
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    }
  }

  async function selectBase(knowledgeBaseId: string) {
    setActiveId(knowledgeBaseId)
    setRenaming(false)
    setSource(null)
    setSearchHits([])
    await loadDocuments(knowledgeBaseId)
  }

  async function createBase(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || newName.trim() === '') {
      return
    }
    setBusy(true)
    try {
      const created = await requestCreateKnowledgeBase(
        newName.trim(),
        requestSignal(),
      )
      setNewName('')
      setBases((current) => [created, ...current])
      setActiveId(created.id)
      setDocuments([])
      setSource(null)
      setSearchHits([])
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  async function renameBase(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (busy || activeBase === null || renameValue.trim() === '') {
      return
    }
    setBusy(true)
    try {
      const updated = await requestRenameKnowledgeBase(
        activeBase.id,
        renameValue.trim(),
        requestSignal(),
      )
      setBases((current) =>
        current.map((item) => (item.id === updated.id ? updated : item)),
      )
      setRenaming(false)
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  async function deleteBase(knowledgeBaseId: string, name: string) {
    if (busy || !window.confirm(`Delete knowledge base "${name}" and all of its documents?`)) {
      return
    }
    setBusy(true)
    try {
      await requestDeleteKnowledgeBase(
        knowledgeBaseId,
        requestSignal(),
      )
      const remaining = bases.filter((item) => item.id !== knowledgeBaseId)
      setBases(remaining)
      const nextId = remaining[0]?.id ?? null
      setActiveId(nextId)
      setRenaming(false)
      setSource(null)
      setSearchHits([])
      if (nextId) {
        await loadDocuments(nextId)
      } else {
        setDocuments([])
      }
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  async function upload(file: File | undefined) {
    if (activeBase === null || file === undefined || busy) {
      return
    }
    setBusy(true)
    try {
      await requestUploadKnowledgeDocument(
        activeBase.id,
        file,
        requestSignal(),
      )
      await loadDocuments(activeBase.id)
      setBases((current) =>
        current.map((item) =>
          item.id === activeBase.id
            ? { ...item, documentCount: item.documentCount + 1 }
            : item,
        ),
      )
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
      if (fileInputRef.current !== null) {
        fileInputRef.current.value = ''
      }
    }
  }

  async function replaceDocument(file: File | undefined) {
    if (activeBase === null || replacingDocumentId === null || file === undefined || busy) {
      return
    }
    setBusy(true)
    try {
      await requestReplaceKnowledgeDocument(
        activeBase.id,
        replacingDocumentId,
        file,
        requestSignal(),
      )
      await loadDocuments(activeBase.id)
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
      setReplacingDocumentId(null)
      if (replaceInputRef.current !== null) {
        replaceInputRef.current.value = ''
      }
    }
  }

  async function retryIngestion(document: KnowledgeDocument) {
    if (activeBase === null || busy) {
      return
    }
    setBusy(true)
    try {
      await requestRetryKnowledgeIngestion(
        activeBase.id,
        document.id,
        requestSignal(),
      )
      await loadDocuments(activeBase.id)
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  async function searchDocuments(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (activeBase === null || searching || searchQuery.trim() === '') {
      return
    }
    setSearching(true)
    try {
      setSearchHits(
        await requestKnowledgeSearch(
          activeBase.id,
          searchQuery.trim(),
          requestSignal(),
        ),
      )
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setSearching(false)
    }
  }

  async function viewSource(document: KnowledgeDocument) {
    if (activeBase === null) {
      return
    }
    setBusy(true)
    try {
      const text = await requestKnowledgeSource(
        activeBase.id,
        document.id,
        requestSignal(),
      )
      setSource({ documentId: document.id, filename: document.filename, text })
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  async function deleteDocument(document: KnowledgeDocument) {
    if (
      activeBase === null ||
      busy ||
      !window.confirm(`Delete document "${document.filename}" and its stored source?`)
    ) {
      return
    }
    setBusy(true)
    try {
      await requestDeleteKnowledgeDocument(
        activeBase.id,
        document.id,
        requestSignal(),
      )
      setDocuments((current) => current.filter((item) => item.id !== document.id))
      setBases((current) =>
        current.map((item) =>
          item.id === activeBase.id
            ? { ...item, documentCount: Math.max(0, item.documentCount - 1) }
            : item,
        ),
      )
      setSource((current) =>
        current?.documentId === document.id ? null : current,
      )
      setError('')
    } catch (caught) {
      handleRequestError(caught)
    } finally {
      setBusy(false)
    }
  }

  return (
    <section className="chat-panel knowledge-panel" aria-label="Knowledge workspace">
      <header className="page-header">
        <p className="eyebrow">Private knowledge</p>
        <h1>Knowledge</h1>
        <p>
          Upload synthetic documents or explicitly authorized non-sensitive public
          material. Private and sensitive documents are not supported in this release.
          Files are stored in the local PostgreSQL database and remain account-private.
        </p>
      </header>

      <div className="knowledge-layout">
        <aside className="knowledge-sidebar" aria-label="Knowledge bases">
          <form className="knowledge-form" onSubmit={createBase}>
            <label htmlFor="knowledge-name">New knowledge base</label>
            <input
              id="knowledge-name"
              value={newName}
              onChange={(event) => setNewName(event.target.value)}
              maxLength={200}
              disabled={busy}
              placeholder="Synthetic manuals"
            />
            <button type="submit" disabled={busy || newName.trim() === ''}>
              Create
            </button>
          </form>

          {loading ? (
            <p className="history-status">Loading knowledge bases…</p>
          ) : (
            <ul className="knowledge-list">
              {bases.map((base) => (
                <li key={base.id}>
                  <button
                    type="button"
                    className={
                      base.id === activeId
                        ? 'conversation-item active'
                        : 'conversation-item'
                    }
                    onClick={() => void selectBase(base.id)}
                    disabled={busy}
                  >
                    <span>{base.name}</span>
                    <small>{base.documentCount} documents</small>
                  </button>
                  <button
                    type="button"
                    className="delete-conversation"
                    aria-label={`Delete knowledge base ${base.name}`}
                    onClick={() => void deleteBase(base.id, base.name)}
                    disabled={busy}
                  >
                    Delete
                  </button>
                </li>
              ))}
            </ul>
          )}
        </aside>

        <section className="knowledge-documents" aria-label="Documents">
          {activeBase === null ? (
            <p className="empty-state">Create a knowledge base to upload documents.</p>
          ) : (
            <>
              <div className="knowledge-heading">
                {renaming ? (
                  <form className="rename-form" onSubmit={renameBase}>
                    <input
                      aria-label="Knowledge base name"
                      value={renameValue}
                      onChange={(event) => setRenameValue(event.target.value)}
                      maxLength={200}
                      disabled={busy}
                      required
                    />
                    <button type="submit" disabled={busy || renameValue.trim() === ''}>
                      Save
                    </button>
                    <button
                      type="button"
                      className="secondary-button"
                      onClick={() => setRenaming(false)}
                    >
                      Cancel
                    </button>
                  </form>
                ) : (
                  <div className="title-row">
                    <h2>{activeBase.name}</h2>
                    <button
                      type="button"
                      className="secondary-button rename-button"
                      onClick={() => {
                        setRenameValue(activeBase.name)
                        setRenaming(true)
                      }}
                      disabled={busy}
                    >
                      Rename
                    </button>
                  </div>
                )}
              </div>

              <div className="knowledge-upload">
                <label htmlFor="knowledge-file">Upload TXT or Markdown (max 64 KiB)</label>
                <input
                  ref={fileInputRef}
                  id="knowledge-file"
                  type="file"
                  accept=".txt,.md,.markdown,text/plain,text/markdown"
                  onChange={(event) => void upload(event.target.files?.[0])}
                  disabled={busy}
                />
                <p className="knowledge-policy">
                  Account source-text limit: 1 MiB. The filename is metadata only;
                  Markdown HTML and external resources are never executed or loaded.
                </p>
              </div>

              <form className="knowledge-search" onSubmit={searchDocuments}>
                <label htmlFor="knowledge-search-query">Search this knowledge base</label>
                <input
                  id="knowledge-search-query"
                  value={searchQuery}
                  onChange={(event) => setSearchQuery(event.target.value)}
                  maxLength={2000}
                  disabled={searching}
                  placeholder="Synthetic refund policy"
                />
                <button type="submit" disabled={searching || searchQuery.trim() === ''}>
                  {searching ? 'Searching…' : 'Search'}
                </button>
              </form>

              {searchHits.length > 0 && (
                <section className="knowledge-search-results" aria-label="Search results">
                  {searchHits.map((hit) => (
                    <article key={hit.chunkId}>
                      <strong>{hit.filename}</strong>
                      <span>
                        Chunk {hit.chunkIndex + 1} · {hit.score.toFixed(4)}
                      </span>
                      <p>{hit.text}</p>
                    </article>
                  ))}
                </section>
              )}

              {documents.length === 0 ? (
                <p className="empty-state">No documents yet.</p>
              ) : (
                <table className="knowledge-table">
                  <thead>
                    <tr>
                      <th scope="col">Document</th>
                      <th scope="col">Status</th>
                      <th scope="col">Version</th>
                      <th scope="col">Size</th>
                      <th scope="col">Actions</th>
                    </tr>
                  </thead>
                  <tbody>
                    {documents.map((document) => (
                      <tr key={document.id} data-testid="knowledge-document">
                        <td>{document.filename}</td>
                        <td>
                          {document.status}
                          {document.versionStatus !== document.status &&
                            ` / ${document.versionStatus}`}
                          {document.failureCode && (
                            <small className="knowledge-failure">{document.failureCode}</small>
                          )}
                        </td>
                        <td>v{document.versionNumber}</td>
                        <td>{document.byteSize} B</td>
                        <td className="knowledge-actions">
                          <button
                            type="button"
                            className="secondary-button"
                            onClick={() => {
                              setReplacingDocumentId(document.id)
                              replaceInputRef.current?.click()
                            }}
                            disabled={busy}
                          >
                            Replace
                          </button>
                          {(document.versionStatus === 'FAILED' ||
                            document.status === 'FAILED') && (
                            <button
                              type="button"
                              className="secondary-button"
                              onClick={() => void retryIngestion(document)}
                              disabled={busy}
                            >
                              Retry
                            </button>
                          )}
                          <button
                            type="button"
                            className="secondary-button"
                            onClick={() => void viewSource(document)}
                            disabled={busy}
                          >
                            View source
                          </button>
                          <button
                            type="button"
                            className="delete-conversation"
                            aria-label={`Delete document ${document.filename}`}
                            onClick={() => void deleteDocument(document)}
                            disabled={busy}
                          >
                            Delete
                          </button>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}

              {source && (
                <section className="knowledge-source" aria-label="Document source">
                  <div className="knowledge-heading">
                    <h3>{source.filename}</h3>
                    <button
                      type="button"
                      className="secondary-button"
                      onClick={() => setSource(null)}
                    >
                      Close source
                    </button>
                  </div>
                  <pre data-testid="knowledge-source">{source.text}</pre>
                </section>
              )}

              <input
                ref={replaceInputRef}
                type="file"
                accept=".txt,.md,.markdown,text/plain,text/markdown"
                hidden
                onChange={(event) => void replaceDocument(event.target.files?.[0])}
              />
            </>
          )}
          {error !== '' && (
            <p className="error-message" role="alert" data-testid="knowledge-error">
              {error}
            </p>
          )}
        </section>
      </div>
    </section>
  )
}
