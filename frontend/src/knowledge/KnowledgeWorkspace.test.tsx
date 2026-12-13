import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { KnowledgeWorkspace } from './KnowledgeWorkspace'

const base = {
  id: 'base-1',
  name: 'Synthetic manual',
  documentCount: 1,
  createdAt: '2026-12-12T00:00:00Z',
  updatedAt: '2026-12-12T00:00:00Z',
}

const document = {
  id: 'document-1',
  knowledgeBaseId: 'base-1',
  filename: 'manual.md',
  status: 'READY',
  activeVersionId: 'version-1',
  versionNumber: 1,
  contentType: 'text/markdown',
  byteSize: 42,
  contentSha256: 'a'.repeat(64),
  versionStatus: 'READY',
  failureCode: null,
  createdAt: '2026-12-12T00:00:00Z',
  updatedAt: '2026-12-12T00:00:00Z',
}

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function page<T>(items: T[]) {
  return json({ items, total: items.length, page: 0, size: 50 })
}

function nonceResponse() {
  return json({
    headerName: 'X-XSRF-TOKEN',
    parameterName: '_csrf',
    token: 'synthetic-token',
    mode: 'FAKE',
    syntheticDataOnly: true,
    externalProviderTransmission: false,
    provider: 'local',
    model: 'deterministic-fake',
    dataPolicy: 'NONE',
    streamTimeoutMs: 15000,
    maxInputCodePoints: 8000,
    ragMaxQueryCodePoints: 2000,
    maxOutputCodePoints: 16000,
    fixtures: [],
  })
}

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

describe('KnowledgeWorkspace', () => {
  it('lists private bases, displays plain source and creates a base', async () => {
    let createdName = ''
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return page([base])
      }
      if (url === '/api/knowledge-bases/base-1/documents?page=0&size=50') {
        return page([document])
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases' && init?.method === 'POST') {
        const body = JSON.parse(String(init.body)) as { name: string }
        createdName = body.name
        return json(
          {
            ...base,
            id: 'base-2',
            name: body.name,
            documentCount: 0,
          },
          201,
        )
      }
      if (url === '/api/knowledge-bases/base-1/documents/document-1/source') {
        return new Response('Synthetic source <img src=x onerror=alert(1)>', {
          status: 200,
          headers: { 'Content-Type': 'text/plain' },
        })
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<KnowledgeWorkspace />)
    expect(await screen.findByRole('heading', { name: 'Synthetic manual' })).toBeVisible()
    expect(await screen.findByText('manual.md')).toBeVisible()

    fireEvent.click(screen.getByRole('button', { name: 'View source' }))
    const source = await screen.findByTestId('knowledge-source')
    expect(source).toHaveTextContent(
      'Synthetic source <img src=x onerror=alert(1)>',
    )
    expect(source.querySelector('img')).toBeNull()

    fireEvent.change(screen.getByLabelText('New knowledge base'), {
      target: { value: 'Second manual' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))
    await waitFor(() => expect(createdName).toBe('Second manual'))
    expect(await screen.findByRole('heading', { name: 'Second manual' })).toBeVisible()
  })

  it('uploads only the selected bounded text file and refreshes the list', async () => {
    let uploadedName = ''
    let uploads = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return page([{ ...base, documentCount: 0 }])
      }
      if (url === '/api/knowledge-bases/base-1/documents?page=0&size=50') {
        return page(uploads === 0 ? [] : [document])
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (
        url.startsWith('/api/knowledge-bases/base-1/documents?filename=') &&
        init?.method === 'POST'
      ) {
        uploadedName = decodeURIComponent(url.split('filename=')[1])
        uploads += 1
        return json(document, 201)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<KnowledgeWorkspace />)
    const input = await screen.findByLabelText('Upload TXT or Markdown (max 64 KiB)')
    const file = new File(['Synthetic knowledge'], 'manual.md', {
      type: 'text/markdown',
    })
    fireEvent.change(input, { target: { files: [file] } })
    await waitFor(() => expect(uploads).toBe(1))
    expect(uploadedName).toBe('manual.md')
    expect(await screen.findByTestId('knowledge-document')).toHaveTextContent(
      'manual.md',
    )
  })

  it('deletes a document through the server after confirmation', async () => {
    let deleted = false
    vi.spyOn(window, 'confirm').mockReturnValue(true)
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return page([base])
      }
      if (url === '/api/knowledge-bases/base-1/documents?page=0&size=50') {
        return page(deleted ? [] : [document])
      }
      if (
        url === '/api/knowledge-bases/base-1/documents/document-1' &&
        init?.method === 'DELETE'
      ) {
        deleted = true
        return new Response(null, { status: 204 })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<KnowledgeWorkspace />)
    const row = await screen.findByTestId('knowledge-document')
    expect(row).toHaveTextContent('manual.md')
    fireEvent.click(screen.getByRole('button', { name: 'Delete document manual.md' }))
    await waitFor(() => expect(deleted).toBe(true))
    await waitFor(() =>
      expect(screen.queryByTestId('knowledge-document')).not.toBeInTheDocument(),
    )
  })

  it('searches the active knowledge base and displays located chunks', async () => {
    let requestedQuery = ''
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return page([base])
      }
      if (url === '/api/knowledge-bases/base-1/documents?page=0&size=50') {
        return page([document])
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (
        url === '/api/knowledge-bases/base-1/search' &&
        init?.method === 'POST'
      ) {
        const body = JSON.parse(String(init.body)) as { query: string }
        requestedQuery = body.query
        return json([
          {
            documentId: 'document-1',
            filename: 'manual.md',
            versionId: 'version-1',
            chunkId: 'chunk-1',
            chunkIndex: 0,
            text: 'Synthetic refund policy',
            startOffset: 0,
            endOffset: 24,
            score: 0.91,
          },
        ])
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<KnowledgeWorkspace />)
    await screen.findByText('manual.md')
    fireEvent.change(screen.getByLabelText('Search this knowledge base'), {
      target: { value: 'refund policy' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Search' }))

    await waitFor(() => expect(requestedQuery).toBe('refund policy'))
    expect(await screen.findByLabelText('Search results')).toHaveTextContent(
      'Synthetic refund policy',
    )
    expect(screen.getByLabelText('Search results')).toHaveTextContent('0.9100')
  })
})
