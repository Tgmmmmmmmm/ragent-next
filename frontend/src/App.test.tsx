import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import App from './App'

const encoder = new TextEncoder()

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

function problem(status: number, code: string, detail = 'Synthetic problem') {
  return new Response(JSON.stringify({ status, code, detail }), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  })
}

function nonceResponse() {
  return json({
    headerName: 'X-XSRF-TOKEN',
    parameterName: '_csrf',
    token: 'synthetic-token',
    mode: 'FAKE',
    syntheticDataOnly: true,
    streamTimeoutMs: 15000,
    fixtures: [],
  })
}

function streamResponse(stream: ReadableStream<Uint8Array>) {
  return new Response(stream, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
  })
}

function event(name: string, data: unknown) {
  return encoder.encode(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`)
}

function completedStream(runId: string, text = 'Fake answer') {
  return streamResponse(
    new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(event('started', { runId, sequence: 1 }))
        controller.enqueue(event('chunk', { runId, sequence: 2, text }))
        controller.enqueue(
          event('done', { runId, sequence: 3, chunks: 1, usage: { known: false } }),
        )
        controller.close()
      },
    }),
  )
}

function conversations(...items: { id: string; title: string }[]) {
  const now = '2026-12-10T00:00:00Z'
  return json({
    items: items.map((item) => ({ ...item, createdAt: now, updatedAt: now })),
    total: items.length,
    page: 0,
    size: 50,
  })
}

function turns(
  ...items: { sequence: number; userMessage: string; assistantMessage: string }[]
) {
  const now = '2026-12-10T00:00:00Z'
  return json({
    items: items.map((item) => ({ ...item, createdAt: now })),
    total: items.length,
    page: 0,
    size: 50,
  })
}

function requestJson(init: RequestInit | undefined): {
  conversationId: string
  runId: string
  newConversation: boolean
  message: string
} {
  return JSON.parse(String(init?.body)) as {
    conversationId: string
    runId: string
    newConversation: boolean
    message: string
  }
}

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

describe('App', () => {
  it('logs in, lists private conversations and loads persisted history', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return new Response(null, { status: 401 })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations({ id: 'conversation-1', title: 'Persisted title' })
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return turns({
          sequence: 1,
          userMessage: 'Synthetic first',
          assistantMessage: 'Synthetic saved answer',
        })
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-123' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    expect(
      await screen.findByRole('heading', { name: 'Persisted title' }),
    ).toBeVisible()
    expect(await screen.findByText('Synthetic saved answer')).toBeVisible()
    expect(screen.getByText('Signed in as alice')).toBeVisible()
  })

  it('creates a conversation for the first message and streams a completion', async () => {
    let chatBody: ReturnType<typeof requestJson> | undefined
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        return json(
          {
            id: 'created-conversation',
            title: 'New chat',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        )
      }
      if (url === '/api/chat') {
        chatBody = requestJson(init)
        return completedStream(chatBody.runId)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    fireEvent.change(await screen.findByLabelText('Message'), {
      target: { value: 'Synthetic question' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))

    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'Fake answer',
    )
    expect(chatBody).toMatchObject({
      conversationId: 'created-conversation',
      newConversation: false,
      message: 'Synthetic question',
    })
  })

  it('stops through an independent request and settles as cancelled', async () => {
    let streamController:
      | ReadableStreamDefaultController<Uint8Array>
      | undefined
    let chatBody: ReturnType<typeof requestJson> | undefined
    let cancelBody: { conversationId: string; runId: string } | undefined
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations({ id: 'conversation-1', title: 'Existing' })
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return turns()
      }
      if (url === '/api/chat/cancel') {
        cancelBody = JSON.parse(String(init?.body)) as {
          conversationId: string
          runId: string
        }
        return json({ ...cancelBody, status: 'CANCELLED' })
      }
      if (url === '/api/chat') {
        chatBody = requestJson(init)
        return streamResponse(
          new ReadableStream<Uint8Array>({
            start(controller) {
              streamController = controller
            },
          }),
        )
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    await waitFor(() => expect(input).not.toBeDisabled())
    fireEvent.change(input, { target: { value: 'Synthetic stop request' } })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(chatBody).toBeDefined())
    streamController?.enqueue(event('started', { runId: chatBody!.runId, sequence: 1 }))
    streamController?.enqueue(
      event('chunk', { runId: chatBody!.runId, sequence: 2, text: 'Partial' }),
    )
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming'),
    )

    fireEvent.click(screen.getByRole('button', { name: 'Stop' }))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Cancelled'),
    )
    expect(cancelBody).toEqual({
      conversationId: 'conversation-1',
      runId: chatBody!.runId,
    })
    streamController?.close()
  })

  it('shows a bounded rejected state for a ProblemDetail', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations({ id: 'conversation-1', title: 'Existing' })
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return turns()
      }
      if (url === '/api/chat') {
        return problem(409, 'duplicate_run', 'Raw server detail '.repeat(100))
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    await waitFor(() => expect(input).not.toBeDisabled())
    fireEvent.change(input, { target: { value: 'Synthetic duplicate' } })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))

    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Rejected'),
    )
    expect(
      screen.getByText('This Run has already been submitted.'),
    ).toBeVisible()
    expect(screen.queryByText(/Raw server detail/)).not.toBeInTheDocument()
  })

  it('deletes a private conversation', async () => {
    let deleted = false
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations(
          ...(deleted ? [] : [{ id: 'conversation-1', title: 'Disposable' }]),
        )
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return turns({
          sequence: 1,
          userMessage: 'Synthetic delete',
          assistantMessage: 'Synthetic answer',
        })
      }
      if (url === '/api/conversations/conversation-1' && init?.method === 'DELETE') {
        deleted = true
        return new Response(null, { status: 204 })
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    expect(
      await screen.findByRole('heading', { name: 'Disposable' }),
    ).toBeVisible()
    fireEvent.click(screen.getByRole('button', { name: 'Delete Disposable' }))
    await waitFor(() => expect(deleted).toBe(true))
    await waitFor(() =>
      expect(screen.queryAllByText('Disposable')).toHaveLength(0),
    )
  })
})
