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

type RequestBody = {
  conversationId: string
  runId: string
  newConversation: boolean
  message: string
  fixtureId?: string
}

type CancelBody = {
  conversationId: string
  runId: string
}

function nonceResponse(
  mode: 'FAKE' | 'STUB' | 'LIVE' = 'FAKE',
  fixtures: { id: string; label: string }[] = [],
) {
  return new Response(
    JSON.stringify({
      headerName: 'X-XSRF-TOKEN',
      parameterName: '_csrf',
      token: 'synthetic-token',
      mode,
      syntheticDataOnly: true,
      streamTimeoutMs: 15000,
      fixtures,
    }),
    {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
    },
  )
}

function streamResponse(stream: ReadableStream<Uint8Array>) {
  return new Response(stream, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
  })
}

function started(runId: string) {
  return encoder.encode(
    `event: started\ndata: ${JSON.stringify({ runId, sequence: 1 })}\n\n`,
  )
}

function chunk(runId: string, text: string, sequence = 2) {
  return encoder.encode(
    `event: chunk\ndata: ${JSON.stringify({
      runId,
      sequence,
      text,
    })}\n\n`,
  )
}

function done(
  runId: string,
  sequence = 3,
  chunks = 1,
  usage?: { known: boolean; inputTokens?: number; outputTokens?: number },
) {
  return encoder.encode(
    `event: done\ndata: ${JSON.stringify({
      runId,
      sequence,
      chunks,
      ...(usage ? { usage } : {}),
    })}\n\n`,
  )
}

function cancelled(runId: string, sequence = 3) {
  return encoder.encode(
    `event: cancelled\ndata: ${JSON.stringify({
      runId,
      sequence,
    })}\n\n`,
  )
}

function cancelResponse(
  conversationId: string,
  runId: string,
  status: 'SUCCEEDED' | 'CANCELLED' | 'FAILED' = 'CANCELLED',
) {
  return new Response(JSON.stringify({ conversationId, runId, status }), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  })
}

function completedResponse(message: string, runId: string) {
  const response = `Fake response to: ${message}`
  const codePoints = Array.from(response)
  const chunks = Array.from(
    { length: Math.ceil(codePoints.length / 32) },
    (_, index) => codePoints.slice(index * 32, (index + 1) * 32).join(''),
  )
  return streamResponse(
    new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(started(runId))
        chunks.forEach((value, index) => {
          controller.enqueue(chunk(runId, value, index + 2))
        })
        controller.enqueue(done(runId, chunks.length + 2, chunks.length))
        controller.close()
      },
    }),
  )
}

async function submitSyntheticMessage(message = 'Synthetic question') {
  fireEvent.change(screen.getByLabelText('Message'), {
    target: { value: message },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Send' }))
}

function requestBody(init: RequestInit | undefined): RequestBody {
  return JSON.parse(String(init?.body)) as RequestBody
}

function cancelBody(init: RequestInit | undefined): CancelBody {
  return JSON.parse(String(init?.body)) as CancelBody
}

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

describe('App', () => {
  it('uses only an approved Live fixture and displays returned usage', async () => {
    let request: RequestBody | undefined
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse('LIVE', [
          { id: 'project-summary', label: 'Synthetic project summary' },
        ])
      }
      request = requestBody(init)
      return streamResponse(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(started(request!.runId))
            controller.enqueue(chunk(request!.runId, 'Live-like output'))
            controller.enqueue(
              done(request!.runId, 3, 1, {
                known: true,
                inputTokens: 21,
                outputTokens: 4,
              }),
            )
            controller.close()
          },
        }),
      )
    })

    render(<App />)
    expect(
      await screen.findByLabelText('Approved synthetic fixture'),
    ).toBeVisible()
    expect(
      screen.queryByRole('textbox', { name: 'Message' }),
    ).not.toBeInTheDocument()
    fireEvent.click(screen.getByRole('button', { name: 'Send' }))

    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    expect(request).toMatchObject({
      fixtureId: 'project-summary',
      message: 'Synthetic project summary',
    })
    expect(screen.getByText('Usage: 21 in / 4 out')).toBeVisible()
  })

  it('shows the first chunk before a gated stream completes', async () => {
    let controller: ReadableStreamDefaultController<Uint8Array> | undefined
    let request: RequestBody | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(streamController) {
        controller = streamController
      },
    })
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      request = requestBody(init)
      return streamResponse(stream)
    })

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => expect(request).toBeDefined())
    controller?.enqueue(started(request!.runId))
    controller?.enqueue(chunk(request!.runId, 'First visible'))
    await waitFor(() => {
      expect(screen.getByTestId('assistant-message')).toHaveTextContent(
        'First visible',
      )
    })
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming')

    controller?.enqueue(done(request!.runId))
    controller?.close()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete')
    })
    expect(screen.getByText('Usage: N/A (unknown)')).toBeVisible()
    expect(request).toMatchObject({
      newConversation: true,
      message: 'Synthetic question',
    })
  })

  it('continues the same conversation and New Chat resets identity and history', async () => {
    const requests: RequestBody[] = []
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      const request = requestBody(init)
      requests.push(request)
      return completedResponse(request.message, request.runId)
    })

    render(<App />)
    await submitSyntheticMessage('Synthetic first')
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    await submitSyntheticMessage('Synthetic second')
    await waitFor(() =>
      expect(screen.getAllByTestId('assistant-message')).toHaveLength(2),
    )
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )

    expect(requests).toHaveLength(2)
    expect(requests[0].newConversation).toBe(true)
    expect(requests[1].newConversation).toBe(false)
    expect(requests[1].conversationId).toBe(requests[0].conversationId)
    expect(requests[1].runId).not.toBe(requests[0].runId)

    fireEvent.click(screen.getByRole('button', { name: 'New chat' }))
    expect(screen.queryByTestId('assistant-message')).not.toBeInTheDocument()
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Ready')

    await submitSyntheticMessage('Synthetic third')
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
    expect(requests[2].newConversation).toBe(true)
    expect(requests[2].conversationId).not.toBe(requests[0].conversationId)
  })

  it('shows bounded rejected state for an HTTP ProblemDetail', async () => {
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            title: 'Conflict',
            detail: 'Raw server detail '.repeat(500),
            code: 'duplicate_run',
          }),
          {
            status: 409,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
      )

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Rejected')
    })
    expect(
      screen.getByText('This Run has already been submitted.'),
    ).toBeVisible()
    expect(screen.queryByText(/Raw server detail/)).not.toBeInTheDocument()
    expect(screen.queryByTestId('assistant-message')).not.toBeInTheDocument()
  })

  it('marks an accepted stream without terminal as unknown and requires New Chat', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      const request = requestBody(init)
      return streamResponse(
        new ReadableStream<Uint8Array>({
          start(controller) {
            controller.enqueue(started(request.runId))
            controller.enqueue(chunk(request.runId, 'Partial unknown'))
            controller.close()
          },
        }),
      )
    })

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Unknown')
    })
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'Partial unknown',
    )
    expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeEnabled()

    fireEvent.click(screen.getByRole('button', { name: 'New chat' }))
    expect(screen.queryByTestId('assistant-message')).not.toBeInTheDocument()
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Ready')
  })

  it('prevents a synchronous double submit from creating two runs', async () => {
    let controller: ReadableStreamDefaultController<Uint8Array> | undefined
    let request: RequestBody | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(streamController) {
        controller = streamController
      },
    })
    const fetchMock = vi.spyOn(globalThis, 'fetch').mockImplementation(
      async (input, init) => {
        if (String(input) === '/api/chat/nonce') {
          return nonceResponse()
        }
        request = requestBody(init)
        return streamResponse(stream)
      },
    )

    render(<App />)
    fireEvent.change(screen.getByLabelText('Message'), {
      target: { value: 'Synthetic double submit' },
    })
    const form = screen.getByRole('button', { name: 'Send' }).closest('form')
    fireEvent.submit(form!)
    fireEvent.submit(form!)

    await waitFor(() => expect(request).toBeDefined())
    expect(fetchMock).toHaveBeenCalledTimes(3)
    expect(screen.getAllByText('Synthetic double submit')).toHaveLength(1)

    controller?.enqueue(started(request!.runId))
    controller?.enqueue(chunk(request!.runId, 'Single response'))
    controller?.enqueue(done(request!.runId))
    controller?.close()
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
  })

  it('stops through an independent request and settles as cancelled', async () => {
    let streamController:
      | ReadableStreamDefaultController<Uint8Array>
      | undefined
    let chatRequest: RequestBody | undefined
    let chatSignal: AbortSignal | null | undefined
    let stopRequest: CancelBody | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        streamController = controller
      },
    })
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (String(input) === '/api/chat/cancel') {
        stopRequest = cancelBody(init)
        return cancelResponse(
          stopRequest.conversationId,
          stopRequest.runId,
          'CANCELLED',
        )
      }
      chatRequest = requestBody(init)
      chatSignal = init?.signal
      return streamResponse(stream)
    })

    render(<App />)
    await submitSyntheticMessage('Synthetic stop request')
    await waitFor(() => expect(chatRequest).toBeDefined())
    streamController?.enqueue(started(chatRequest!.runId))
    streamController?.enqueue(chunk(chatRequest!.runId, 'Partial output'))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming'),
    )

    fireEvent.click(screen.getByRole('button', { name: 'Stop' }))

    expect(screen.getByTestId('chat-status')).toHaveTextContent('Stopping')
    await waitFor(() => expect(stopRequest).toBeDefined())
    expect(stopRequest).toEqual({
      conversationId: chatRequest!.conversationId,
      runId: chatRequest!.runId,
    })
    expect(chatSignal?.aborted).toBe(false)
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Cancelled'),
    )
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'cancelled',
    )

    streamController?.enqueue(
      chunk(chatRequest!.runId, 'Late output after confirmation', 3),
    )
    streamController?.enqueue(cancelled(chatRequest!.runId, 4))
    streamController?.close()
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: 'Stop' })).not.toBeInTheDocument(),
    )
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Cancelled')
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'Partial output',
    )
    expect(screen.getByTestId('assistant-message')).not.toHaveTextContent(
      'Late output after confirmation',
    )
  })

  it('does not mark an output complete when Stop races with a server success', async () => {
    let streamController:
      | ReadableStreamDefaultController<Uint8Array>
      | undefined
    let request: RequestBody | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        streamController = controller
      },
    })
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (String(input) === '/api/chat/cancel') {
        const stop = cancelBody(init)
        return cancelResponse(
          stop.conversationId,
          stop.runId,
          'SUCCEEDED',
        )
      }
      request = requestBody(init)
      return streamResponse(stream)
    })

    render(<App />)
    await submitSyntheticMessage('Synthetic completion race')
    await waitFor(() => expect(request).toBeDefined())
    streamController?.enqueue(started(request!.runId))
    streamController?.enqueue(chunk(request!.runId, 'Complete first'))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming'),
    )

    fireEvent.click(screen.getByRole('button', { name: 'Stop' }))
    await waitFor(() =>
      expect(
        screen.getByText(
          'Completion won the Stop race; waiting for the final output.',
        ),
      ).toBeVisible(),
    )
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Stopping')

    streamController?.enqueue(done(request!.runId))
    streamController?.close()
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete'),
    )
  })

  it('ignores a late Stop response after the user starts a new chat', async () => {
    let streamController:
      | ReadableStreamDefaultController<Uint8Array>
      | undefined
    let request: RequestBody | undefined
    let resolveCancel: (() => void) | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        streamController = controller
      },
    })
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (String(input) === '/api/chat/cancel') {
        const stop = cancelBody(init)
        return new Promise<Response>((resolve) => {
          resolveCancel = () =>
            resolve(
              cancelResponse(
                stop.conversationId,
                stop.runId,
                'CANCELLED',
              ),
            )
        })
      }
      request = requestBody(init)
      return streamResponse(stream)
    })

    render(<App />)
    await submitSyntheticMessage('Synthetic late stop response')
    await waitFor(() => expect(request).toBeDefined())
    streamController?.enqueue(started(request!.runId))
    streamController?.enqueue(chunk(request!.runId, 'Old output'))
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming'),
    )
    fireEvent.click(screen.getByRole('button', { name: 'Stop' }))
    await waitFor(() => expect(resolveCancel).toBeTypeOf('function'))

    streamController?.enqueue(cancelled(request!.runId))
    streamController?.close()
    await waitFor(() =>
      expect(screen.queryByRole('button', { name: 'Stop' })).not.toBeInTheDocument(),
    )
    fireEvent.click(screen.getByRole('button', { name: 'New chat' }))
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Ready')

    resolveCancel?.()
    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Ready'),
    )
    expect(screen.queryByTestId('assistant-message')).not.toBeInTheDocument()
  })

  it('aborts and flags an unknown result when Stop cannot identify the Run', async () => {
    let chatSignal: AbortSignal | null | undefined
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input, init) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      if (String(input) === '/api/chat/cancel') {
        return new Response(
          JSON.stringify({
            title: 'Not Found',
            status: 404,
            code: 'run_not_found',
          }),
          {
            status: 404,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        )
      }
      chatSignal = init?.signal
      return new Promise<Response>((_resolve, reject) => {
        init?.signal?.addEventListener('abort', () => {
          reject(new DOMException('Aborted', 'AbortError'))
        })
      })
    })

    render(<App />)
    await submitSyntheticMessage('Synthetic unknown stop')
    fireEvent.click(screen.getByRole('button', { name: 'Stop' }))

    await waitFor(() =>
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Unknown'),
    )
    expect(chatSignal?.aborted).toBe(true)
    expect(
      screen.getByText(
        'The Stop result is unknown. The response was aborted; start a new chat before continuing.',
      ),
    ).toBeVisible()
    expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeEnabled()
  })

  it('treats timeout after POST dispatch but before Response as unknown', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(
      async (input, init) =>
        String(input) === '/api/chat/nonce'
          ? nonceResponse()
          : new Promise<Response>((_resolve, reject) => {
              init?.signal?.addEventListener('abort', () => {
                reject(new DOMException('Aborted', 'AbortError'))
              })
            }),
    )

    render(<App streamTimeoutMs={20} />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Unknown')
    })
    expect(
      screen.getByText(
        'The request timed out after it was sent; its result is unknown.',
      ),
    ).toBeVisible()
    expect(screen.getByTestId('assistant-message')).toHaveTextContent('unknown')
    expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeEnabled()
  })

  it('treats a network failure after POST dispatch but before Response as unknown', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      if (String(input) === '/api/chat/nonce') {
        return nonceResponse()
      }
      throw new TypeError('Synthetic network disconnect')
    })

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Unknown')
    })
    expect(
      screen.getByText(
        'The request was sent, but its result is unknown.',
      ),
    ).toBeVisible()
    expect(screen.getByTestId('assistant-message')).toHaveTextContent('unknown')
    expect(screen.getByRole('button', { name: 'Send' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'New chat' })).toBeEnabled()
  })

  it('keeps a pre-POST nonce failure as rejected', async () => {
    let nonceCalls = 0
    vi.spyOn(globalThis, 'fetch').mockImplementation(async (input) => {
      if (String(input) === '/api/chat/nonce' && nonceCalls++ === 0) {
        return nonceResponse()
      }
      throw new TypeError('Synthetic nonce network failure')
    })

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Rejected')
    })
    expect(
      screen.getByText('The local request could not be sent.'),
    ).toBeVisible()
    expect(screen.queryByTestId('assistant-message')).not.toBeInTheDocument()
  })
})
