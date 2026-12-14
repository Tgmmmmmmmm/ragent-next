import {
  act,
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

function chatStatusResponse() {
  return json({
    mode: 'FAKE',
    syntheticDataOnly: true,
    externalProviderTransmission: false,
    provider: 'local',
    model: 'deterministic-fake',
    dataPolicy: 'NONE',
    authorizationState: 'NOT_APPLICABLE',
    validFrom: null,
    expiresAt: null,
    maxCalls: null,
    usedCalls: 0,
    maxInputTokensPerCall: null,
    maxOutputTokensPerCall: null,
    deadlineMs: null,
    maxCostUsd: null,
    estimatedSettledUsd: null,
    unreleasedReservationUsd: null,
    availableUsd: null,
    unknownReservations: 0,
    actualProviderBill: 'NOT_APPLICABLE',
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

function completedStream(
  runId: string,
  text = 'Fake answer',
  citations: unknown[] = [],
) {
  return streamResponse(
    new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(event('started', { runId, sequence: 1 }))
        controller.enqueue(event('chunk', { runId, sequence: 2, text }))
        controller.enqueue(
          event('done', {
            runId,
            sequence: 3,
            chunks: 1,
            usage: { known: false },
            citations,
          }),
        )
        controller.close()
      },
    }),
  )
}

function conversations(...items: { id: string; title: string }[]) {
  const now = '2026-12-10T00:00:00Z'
  return json({
    items: items.map((item) => ({
      ...item,
      mode: 'FAKE',
      purpose: 'CHAT',
      knowledgeBaseId: null,
      createdAt: now,
      updatedAt: now,
    })),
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
    items: items.map((item) => ({
      ...item,
      createdAt: now,
      citations: [],
    })),
    total: items.length,
    page: 0,
    size: 50,
  })
}

function knowledgeBases(...items: { id: string; name: string }[]) {
  const now = '2026-12-10T00:00:00Z'
  return json({
    items: items.map((item) => ({
      ...item,
      documentCount: 1,
      createdAt: now,
      updatedAt: now,
    })),
    total: items.length,
    page: 0,
    size: 50,
  })
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((promiseResolve, promiseReject) => {
    resolve = promiseResolve
    reject = promiseReject
  })
  return { promise, resolve, reject }
}

function requestJson(init: RequestInit | undefined): {
  conversationId: string
  runId: string
  newConversation: boolean
  message: string
  confirmedMode: string
  externalProviderConfirmed: boolean
  purpose: 'CHAT' | 'RAG'
  knowledgeBaseId?: string
} {
  return JSON.parse(String(init?.body)) as {
    conversationId: string
    runId: string
    newConversation: boolean
    message: string
    confirmedMode: string
    externalProviderConfirmed: boolean
    purpose: 'CHAT' | 'RAG'
    knowledgeBaseId?: string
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
      if (url === '/api/chat/status') {
        return chatStatusResponse()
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
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        return json(
          {
            id: 'created-conversation',
            title: 'New chat',
            mode: 'FAKE',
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
      if (url === '/api/chat/status') {
        return chatStatusResponse()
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
    const viewport = screen.getByTestId('conversation-viewport')
    const composer = screen.getByTestId('composer')
    const stop = screen.getByTestId('stop-button')
    expect(viewport.contains(composer)).toBe(false)
    expect(composer).toContainElement(stop)
    expect(stop).toBeVisible()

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

  it('auto-follows chunks only while the message viewport is at the bottom', async () => {
    let streamController:
      | ReadableStreamDefaultController<Uint8Array>
      | undefined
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
        return conversations({ id: 'conversation-1', title: 'Existing' })
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return turns()
      }
      if (url === '/api/chat' && init?.method === 'POST') {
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
    fireEvent.change(input, { target: { value: 'Synthetic scroll test' } })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(chatBody).toBeDefined())

    const viewport = screen.getByTestId('conversation-viewport')
    Object.defineProperty(viewport, 'scrollHeight', {
      configurable: true,
      value: 1000,
    })
    Object.defineProperty(viewport, 'clientHeight', {
      configurable: true,
      value: 400,
    })

    viewport.scrollTop = 100
    fireEvent.scroll(viewport)
    streamController?.enqueue(
      event('started', { runId: chatBody!.runId, sequence: 1 }),
    )
    streamController?.enqueue(
      event('chunk', { runId: chatBody!.runId, sequence: 2, text: 'Partial' }),
    )
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming'),
    )
    expect(viewport.scrollTop).toBe(100)

    viewport.scrollTop = 1200
    fireEvent.scroll(viewport)
    Object.defineProperty(viewport, 'scrollHeight', {
      configurable: true,
      value: 2200,
    })
    streamController?.enqueue(
      event('chunk', { runId: chatBody!.runId, sequence: 3, text: ' more' }),
    )
    await waitFor(() => expect(viewport.scrollTop).toBe(2200))

    viewport.scrollTop = 100
    fireEvent.scroll(viewport)
    Object.defineProperty(viewport, 'scrollHeight', {
      configurable: true,
      value: 2800,
    })
    streamController?.enqueue(
      event('chunk', { runId: chatBody!.runId, sequence: 4, text: ' kept' }),
    )
    await waitFor(() =>
      expect(screen.getByTestId('assistant-message')).toHaveTextContent(
        'Partial more kept',
      ),
    )
    expect(viewport.scrollTop).toBe(100)
    streamController?.close()
  })

  it('scrolls a newly loaded long history to its latest message', async () => {
    const history = deferred<Response>()
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations({ id: 'conversation-1', title: 'Long history' })
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations/conversation-1/turns?page=0&size=50') {
        return history.promise
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const viewport = await screen.findByTestId('conversation-viewport')
    Object.defineProperty(viewport, 'scrollHeight', {
      configurable: true,
      value: 2400,
    })
    Object.defineProperty(viewport, 'clientHeight', {
      configurable: true,
      value: 600,
    })
    history.resolve(
      turns(
        ...Array.from({ length: 20 }, (_, index) => ({
          sequence: index + 1,
          userMessage: `Synthetic question ${index + 1}`,
          assistantMessage: `Synthetic answer ${index + 1}`,
        })),
      ),
    )

    await waitFor(() => expect(viewport.scrollTop).toBe(2400))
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

  it('uses an explicit per-request Live send action without a persistent acknowledgement', async () => {
    const liveNonce = {
      headerName: 'X-XSRF-TOKEN',
      parameterName: '_csrf',
      token: 'synthetic-token',
      mode: 'LIVE',
      syntheticDataOnly: false,
      externalProviderTransmission: true,
      provider: 'api.deepseek.com',
      model: 'deepseek-flash',
      dataPolicy: 'PRODUCT_NON_SENSITIVE',
      streamTimeoutMs: 130000,
      maxInputCodePoints: 8000,
      ragMaxQueryCodePoints: 2000,
      maxOutputCodePoints: 16000,
      fixtures: [],
    }
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/chat/nonce') {
        return json(liveNonce)
      }
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/chat/status') {
        return json({
          ...liveNonce,
          authorizationState: 'ACTIVE',
          validFrom: '2026-12-10T00:00:00Z',
          expiresAt: '2026-12-11T00:00:00Z',
          maxCalls: 10,
          usedCalls: 1,
          maxInputTokensPerCall: 32768,
          maxOutputTokensPerCall: 4096,
          deadlineMs: 120000,
          maxCostUsd: '1.000000000000',
          estimatedSettledUsd: '0.010000000000',
          unreleasedReservationUsd: '0.020000000000',
          availableUsd: '0.970000000000',
          unknownReservations: 1,
          actualProviderBill: 'UNCONFIRMED',
        })
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    fireEvent.change(input, {
      target: { value: 'Ordinary non-sensitive text' },
    })
    const send = screen.getByRole('button', {
      name: 'Confirm and send Live',
    })
    expect(send).toBeEnabled()
    expect(
      screen.getByText(/This message and the selected earlier successful turns/),
    ).toBeVisible()
    expect(screen.queryByText(/retrieved original text/)).not.toBeInTheDocument()
    fireEvent.change(screen.getByLabelText('New conversation type'), {
      target: { value: 'RAG' },
    })
    expect(
      screen.getByText(/retrieved original text from the selected knowledge base/),
    ).toBeVisible()
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
    expect(
      screen.getByText(/Each send requires the explicit/),
    ).toBeVisible()
    expect(screen.getByText(/supplier\s+bill: UNCONFIRMED/)).toBeVisible()
  })

  it('keeps Send disabled while the runtime mode is still unknown', async () => {
    let resolveNonce: ((response: Response) => void) | undefined
    let chatPosts = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return await new Promise<Response>((resolve) => {
          resolveNonce = resolve
        })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        chatPosts += 1
        return problem(400, 'unexpected_dispatch')
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    fireEvent.change(input, { target: { value: 'Synthetic waiting mode' } })
    expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled()
    expect(chatPosts).toBe(0)
    resolveNonce?.(nonceResponse())
  })

  it('sends each Live request through the explicit action without retaining authorization', async () => {
    const liveNonce = {
      headerName: 'X-XSRF-TOKEN',
      parameterName: '_csrf',
      token: 'synthetic-token',
      mode: 'LIVE',
      syntheticDataOnly: false,
      externalProviderTransmission: true,
      provider: 'api.deepseek.com',
      model: 'deepseek-flash',
      dataPolicy: 'PRODUCT_NON_SENSITIVE',
      streamTimeoutMs: 130000,
      maxInputCodePoints: 8000,
      ragMaxQueryCodePoints: 2000,
      maxOutputCodePoints: 16000,
      fixtures: [],
    }
    const confirm = vi.spyOn(window, 'confirm')
    const chatBodies: ReturnType<typeof requestJson>[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        return json(liveNonce)
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/chat/status') {
        return json({
          ...liveNonce,
          authorizationState: 'ACTIVE',
          validFrom: '2026-12-10T00:00:00Z',
          expiresAt: '2026-12-11T00:00:00Z',
          maxCalls: 10,
          usedCalls: 1,
          maxInputTokensPerCall: 32768,
          maxOutputTokensPerCall: 4096,
          deadlineMs: 120000,
          maxCostUsd: '1.000000000000',
          estimatedSettledUsd: '0.010000000000',
          unreleasedReservationUsd: '0.020000000000',
          availableUsd: '0.970000000000',
          unknownReservations: 1,
          actualProviderBill: 'UNCONFIRMED',
        })
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        return json(
          {
            id: 'live-created-conversation',
            title: 'New chat',
            mode: 'LIVE',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        )
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        const chatBody = requestJson(init)
        chatBodies.push(chatBody)
        return completedStream(chatBody.runId)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    fireEvent.change(input, {
      target: { value: 'Ordinary non-sensitive text' },
    })
    fireEvent.click(
      screen.getByRole('button', { name: 'Confirm and send Live' }),
    )
    await waitFor(() => expect(chatBodies).toHaveLength(1))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    fireEvent.change(input, {
      target: { value: 'Second ordinary non-sensitive text' },
    })
    fireEvent.click(
      screen.getByRole('button', { name: 'Confirm and send Live' }),
    )
    await waitFor(() => expect(chatBodies).toHaveLength(2))
    expect(chatBodies).toEqual([
      expect.objectContaining({
        confirmedMode: 'LIVE',
        externalProviderConfirmed: true,
      }),
      expect.objectContaining({
        confirmedMode: 'LIVE',
        externalProviderConfirmed: true,
      }),
    ])
    expect(confirm).not.toHaveBeenCalled()
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument()
  })

  it('keeps the latest model-status failure when an older success returns late', async () => {
    const first = deferred<Response>()
    const second = deferred<Response>()
    let statusCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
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
      if (url === '/api/chat/status') {
        statusCalls += 1
        return statusCalls === 1 ? first.promise : second.promise
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await waitFor(() => expect(statusCalls).toBe(1))
    await act(async () => {
      window.dispatchEvent(new Event('focus'))
      await Promise.resolve()
    })
    await waitFor(() => expect(statusCalls).toBe(2))

    await act(async () => {
      second.resolve(problem(503, 'status_unavailable'))
      await second.promise
    })
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: unknown (stale)',
      ),
    )

    await act(async () => {
      first.resolve(chatStatusResponse())
      await first.promise
    })
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: unknown (stale)',
      ),
    )
  })

  it('keeps the latest model-status success when an older failure returns late', async () => {
    const first = deferred<Response>()
    let statusCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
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
      if (url === '/api/chat/status') {
        statusCalls += 1
        if (statusCalls === 1) {
          return first.promise
        }
        return json({
          ...(await chatStatusResponse().json()),
          authorizationState: 'ACTIVE',
        })
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await waitFor(() => expect(statusCalls).toBe(1))
    await act(async () => {
      window.dispatchEvent(new Event('focus'))
      await Promise.resolve()
    })
    await waitFor(() => expect(statusCalls).toBe(2))
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: ACTIVE',
      ),
    )

    await act(async () => {
      first.resolve(problem(503, 'status_unavailable'))
      await first.promise
    })
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: ACTIVE',
      ),
    )
  })

  it('does not let an older runtime success overwrite a newer runtime failure', async () => {
    const first = deferred<Response>()
    let runtimeCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/chat/nonce') {
        runtimeCalls += 1
        return runtimeCalls === 1
          ? first.promise
          : problem(503, 'runtime_unavailable')
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await waitFor(() => expect(runtimeCalls).toBe(1))
    await screen.findByText('Signed in as alice')
    await act(async () => {
      window.dispatchEvent(new Event('focus'))
      await Promise.resolve()
    })
    await waitFor(() => expect(runtimeCalls).toBe(2))
    await waitFor(() =>
      expect(screen.getByText(/Mode unavailable/)).toBeVisible(),
    )

    await act(async () => {
      first.resolve(nonceResponse())
      await first.promise
    })
    await waitFor(() =>
      expect(screen.getByText(/Mode unavailable/)).toBeVisible(),
    )
  })

  it('does not update model status after unmount', async () => {
    const status = deferred<Response>()
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {})
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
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
      if (url === '/api/chat/status') {
        return status.promise
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    const view = render(<App />)
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: checking',
      ),
    )
    view.unmount()
    await act(async () => {
      status.resolve(chatStatusResponse())
      await status.promise
    })
    expect(screen.queryByLabelText('Model status')).not.toBeInTheDocument()
    expect(consoleError).not.toHaveBeenCalled()
  })

  it('locks the first submit before conversation creation can resolve', async () => {
    const created = deferred<Response>()
    let conversationPosts = 0
    let chatPosts = 0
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
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        conversationPosts += 1
        return conversationPosts === 1
          ? created.promise
          : json({ id: 'unexpected-second-conversation' }, 201)
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        chatPosts += 1
        const body = requestJson(init)
        return completedStream(body.runId)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    fireEvent.change(input, { target: { value: 'Synthetic first submit' } })
    const send = screen.getByRole('button', { name: 'Send' })
    fireEvent.click(send)
    fireEvent.click(send)
    fireEvent.click(screen.getByRole('button', { name: 'New chat' }))

    await waitFor(() => expect(conversationPosts).toBe(1))
    expect(chatPosts).toBe(0)
    await act(async () => {
      created.resolve(
        json(
          {
            id: 'created-once',
            title: 'New chat',
            mode: 'FAKE',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        ),
      )
      await created.promise
    })
    await waitFor(() => expect(chatPosts).toBe(1))
    expect(conversationPosts).toBe(1)
  })

  it('does not apply a previous account conversation creation after login switch', async () => {
    const created = deferred<Response>()
    let conversationPosts = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'alice' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'bob' })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        conversationPosts += 1
        return created.promise
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as alice')
    fireEvent.click(screen.getByRole('button', { name: 'New chat' }))
    await waitFor(() => expect(conversationPosts).toBe(1))

    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'bob' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-456' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as bob')

    await act(async () => {
      created.resolve(
        json(
          {
            id: 'alice-private-draft',
            title: 'alice private draft',
            mode: 'FAKE',
            purpose: 'CHAT',
            knowledgeBaseId: null,
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        ),
      )
      await created.promise
    })

    expect(screen.queryByText('alice private draft')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeEnabled()
  })

  it('does not apply a previous account conversation list after login switch', async () => {
    const staleList = deferred<Response>()
    let listCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        listCalls += 1
        return listCalls === 1
          ? staleList.promise
          : conversations()
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    await waitFor(() => expect(listCalls).toBe(1))
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-678' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as alice')

    await act(async () => {
      staleList.resolve(
        conversations({ id: 'bob-private', title: 'bob private history' }),
      )
      await staleList.promise
    })

    expect(screen.queryByText('bob private history')).not.toBeInTheDocument()
  })

  it('does not let a previous account 401 sign out the current account', async () => {
    const staleList = deferred<Response>()
    let listCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        listCalls += 1
        return listCalls === 1 ? staleList.promise : conversations()
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    await waitFor(() => expect(listCalls).toBe(1))
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-234' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as alice')

    await act(async () => {
      staleList.resolve(problem(401, 'unauthorized'))
      await staleList.promise
    })

    expect(screen.getByText('Signed in as alice')).toBeVisible()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeVisible()
    expect(screen.queryByRole('heading', { name: 'Sign in' })).not.toBeInTheDocument()
  })

  it('allows only one logout request across rapid clicks', async () => {
    const logoutResponse = deferred<Response>()
    let logoutCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        logoutCalls += 1
        return logoutResponse.promise
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    const logout = screen.getByRole('button', { name: 'Sign out' })
    fireEvent.click(logout)
    fireEvent.click(logout)
    await waitFor(() => expect(logoutCalls).toBe(1))
    expect(screen.getByRole('button', { name: 'Signing out…' })).toBeDisabled()

    await act(async () => {
      logoutResponse.resolve(new Response(null, { status: 204 }))
      await logoutResponse.promise
    })
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-456' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))

    expect(await screen.findByText('Signed in as alice')).toBeVisible()
    expect(logoutCalls).toBe(1)
  })

  it('does not restore an old history error after a current-session 401', async () => {
    let listCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        listCalls += 1
        return listCalls === 1
          ? conversations({ id: 'bob-conversation', title: 'Bob chat' })
          : conversations()
      }
      if (url === '/api/conversations/bob-conversation/turns?page=0&size=50') {
        return problem(401, 'unauthorized')
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-567' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as alice')

    expect(
      screen.queryByText('The conversation history could not be loaded.'),
    ).not.toBeInTheDocument()
    expect(screen.getByLabelText('Message')).toBeEnabled()
  })

  it('returns to sign in when the knowledge workspace receives a 401', async () => {
    let knowledgeCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        knowledgeCalls += 1
        return knowledgeCalls === 1
          ? knowledgeBases()
          : problem(401, 'unauthorized')
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    await waitFor(() => expect(knowledgeCalls).toBe(1))
    fireEvent.click(screen.getByRole('button', { name: 'Knowledge' }))

    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
  })

  it('returns to sign in when a knowledge write nonce is unauthorized', async () => {
    let nonceCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/nonce') {
        nonceCalls += 1
        return nonceCalls === 1
          ? nonceResponse()
          : problem(401, 'unauthorized')
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/knowledge-bases' && init?.method === 'POST') {
        throw new Error('The unauthorized nonce must stop the knowledge write')
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    fireEvent.click(screen.getByRole('button', { name: 'Knowledge' }))
    fireEvent.change(await screen.findByLabelText('New knowledge base'), {
      target: { value: 'Expired session manual' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Create' }))

    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
  })

  it('does not let a previous account knowledge 401 sign out the current account', async () => {
    const staleKnowledge = deferred<Response>()
    let knowledgeCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        return conversations()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        knowledgeCalls += 1
        if (knowledgeCalls === 1) {
          return knowledgeBases()
        }
        if (knowledgeCalls === 2) {
          return staleKnowledge.promise
        }
        return knowledgeBases()
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await screen.findByText('Signed in as bob')
    fireEvent.click(screen.getByRole('button', { name: 'Knowledge' }))
    await waitFor(() => expect(knowledgeCalls).toBe(2))
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-678' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as alice')

    await act(async () => {
      staleKnowledge.resolve(problem(401, 'unauthorized'))
      await staleKnowledge.promise
    })

    expect(screen.getByText('Signed in as alice')).toBeVisible()
    expect(screen.queryByRole('heading', { name: 'Sign in' })).not.toBeInTheDocument()
  })

  it('does not apply previous account history after login switch', async () => {
    const staleHistory = deferred<Response>()
    let historyCalls = 0
    let listCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        listCalls += 1
        return listCalls === 1
          ? conversations({ id: 'bob-conversation', title: 'Bob chat' })
          : conversations({ id: 'alice-conversation', title: 'Alice chat' })
      }
      if (url === '/api/conversations/bob-conversation/turns?page=0&size=50') {
        historyCalls += 1
        return staleHistory.promise
      }
      if (url === '/api/conversations/alice-conversation/turns?page=0&size=50') {
        return turns({
          sequence: 1,
          userMessage: 'Synthetic Alice question',
          assistantMessage: 'Alice saved answer',
        })
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    await waitFor(() => expect(historyCalls).toBe(1))
    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-901' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    expect(await screen.findByText('Alice saved answer')).toBeVisible()

    await act(async () => {
      staleHistory.resolve(
        turns({
          sequence: 1,
          userMessage: 'Synthetic Bob question',
          assistantMessage: 'Bob private answer',
        }),
      )
      await staleHistory.promise
    })

    expect(screen.getByText('Alice saved answer')).toBeVisible()
    expect(screen.queryByText('Bob private answer')).not.toBeInTheDocument()
  })

  it('clears account loading and draft state after login switch', async () => {
    const firstList = deferred<Response>()
    const staleHistory = deferred<Response>()
    let listCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      const url = String(input)
      if (url === '/api/auth/me') {
        return json({ username: 'bob' })
      }
      if (url === '/api/auth/logout') {
        return new Response(null, { status: 204 })
      }
      if (url === '/api/auth/login') {
        return json({ username: 'alice' })
      }
      if (url === '/api/conversations?page=0&size=50') {
        listCalls += 1
        return listCalls === 1
          ? firstList.promise
          : conversations()
      }
      if (url === '/api/conversations/bob-conversation/turns?page=0&size=50') {
        return staleHistory.promise
      }
      if (url === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases()
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const message = await screen.findByLabelText('Message')
    fireEvent.change(message, { target: { value: 'bob unsent draft' } })
    await waitFor(() => expect(listCalls).toBe(1))
    await act(async () => {
      firstList.resolve(
        conversations({ id: 'bob-conversation', title: 'Bob chat' }),
      )
      await firstList.promise
    })
    expect(
      await screen.findByText('Loading conversation history…'),
    ).toBeVisible()

    fireEvent.click(screen.getByRole('button', { name: 'Sign out' }))
    expect(await screen.findByRole('heading', { name: 'Sign in' })).toBeVisible()
    fireEvent.change(screen.getByLabelText('Username'), {
      target: { value: 'alice' },
    })
    fireEvent.change(screen.getByLabelText('Password'), {
      target: { value: 'synthetic-pass-345' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Sign in' }))
    await screen.findByText('Signed in as alice')

    expect(screen.queryByText('Loading conversation history…')).not.toBeInTheDocument()
    expect(screen.getByLabelText('Message')).toHaveValue('')
    expect(screen.getByLabelText('Message')).toBeEnabled()
  })

  it('releases the first-submit lock after creation failure and cancellation', async () => {
    let conversationPosts = 0
    let chatPosts = 0
    const cancellable = deferred<Response>()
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
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        conversationPosts += 1
        if (conversationPosts === 1) {
          throw problem(503, 'conversation_unavailable')
        }
        if (conversationPosts === 2) {
          return cancellable.promise
        }
        return json(
          {
            id: 'retry-created',
            title: 'New chat',
            mode: 'FAKE',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        )
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        chatPosts += 1
        const body = requestJson(init)
        return completedStream(body.runId)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    const input = await screen.findByLabelText('Message')
    fireEvent.change(input, { target: { value: 'Synthetic retry submit' } })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() =>
      expect(
        screen.getByText('A new conversation could not be created.'),
      ).toBeVisible(),
    )

    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(conversationPosts).toBe(2))
    await act(async () => {
      cancellable.reject(new DOMException('aborted', 'AbortError'))
      await cancellable.promise.catch(() => undefined)
    })
    expect(chatPosts).toBe(0)

    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(conversationPosts).toBe(3))
    await waitFor(() => expect(chatPosts).toBe(1))
  })

  it('marks model status stale when a terminal refresh fails instead of claiming ACTIVE', async () => {
    let statusCalls = 0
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
            id: 'status-refresh-conversation',
            title: 'New chat',
            mode: 'FAKE',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        )
      }
      if (url === '/api/chat/status') {
        statusCalls += 1
        return statusCalls === 1
          ? chatStatusResponse()
          : problem(503, 'status_unavailable')
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        chatBody = requestJson(init)
        return completedStream(chatBody.runId)
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    fireEvent.change(await screen.findByLabelText('Message'), {
      target: { value: 'Synthetic status refresh' },
    })
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    await waitFor(() => expect(statusCalls).toBeGreaterThan(1))
    await waitFor(() =>
      expect(screen.getByLabelText('Model status')).toHaveTextContent(
        'Authorization: unknown (stale)',
      ),
    )
  })

  it('creates RAG conversations with their knowledge base and renders server citations', async () => {
    let createBody: { purpose: string; knowledgeBaseId: string } | undefined
    let chatBody: ReturnType<typeof requestJson> | undefined
    const citation = {
      index: 2,
      documentId: '44444444-4444-4444-8444-444444444444',
      versionId: '55555555-5555-4555-8555-555555555555',
      chunkId: '66666666-6666-4666-8666-666666666666',
      filename: 'refund.md',
      startOffset: 0,
      endOffset: 42,
    }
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
      if (url === '/api/knowledge-bases?page=0&size=50') {
        return knowledgeBases({ id: 'knowledge-1', name: 'Policies' })
      }
      if (url === '/api/chat/status') {
        return chatStatusResponse()
      }
      if (url === '/api/conversations' && init?.method === 'POST') {
        createBody = JSON.parse(String(init.body)) as typeof createBody
        return json(
          {
            id: 'rag-conversation',
            title: 'New chat',
            mode: 'FAKE',
            purpose: 'RAG',
            knowledgeBaseId: 'knowledge-1',
            createdAt: '2026-12-10T00:00:00Z',
            updatedAt: '2026-12-10T00:00:00Z',
          },
          201,
        )
      }
      if (url === '/api/chat' && init?.method === 'POST') {
        chatBody = requestJson(init)
        return completedStream(
          chatBody.runId,
          'Refund answer [2].',
          [citation],
        )
      }
      throw new Error(`Unexpected request: ${url}`)
    })

    render(<App />)
    fireEvent.change(await screen.findByLabelText('New conversation type'), {
      target: { value: 'RAG' },
    })
    await screen.findByText('0 / 2000')
    await screen.findByRole('option', { name: 'Policies' })
    fireEvent.change(screen.getByLabelText('Knowledge base'), {
      target: { value: 'knowledge-1' },
    })
    fireEvent.change(screen.getByLabelText('Message'), {
      target: { value: 'When do synthetic refunds arrive?' },
    })
    fireEvent.change(screen.getByLabelText('Message'), {
      target: { value: 'x'.repeat(2001) },
    })
    expect(screen.getByLabelText('Message')).toHaveValue(
      'When do synthetic refunds arrive?',
    )
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))

    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    expect(createBody).toEqual({
      purpose: 'RAG',
      knowledgeBaseId: 'knowledge-1',
    })
    expect(chatBody).toEqual(
      expect.objectContaining({
        purpose: 'RAG',
        knowledgeBaseId: 'knowledge-1',
      }),
    )
    expect(screen.getByLabelText('Answer sources')).toHaveTextContent(
      '[2] refund.md at characters 0–42',
    )
    expect(screen.getByLabelText('Answer sources')).not.toHaveTextContent(
      '1. [2]',
    )
  })
})
