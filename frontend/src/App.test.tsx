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

function nonceResponse() {
  return new Response(
    JSON.stringify({
      headerName: 'X-XSRF-TOKEN',
      parameterName: '_csrf',
      token: 'synthetic-token',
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

function chunk(text: string) {
  return encoder.encode(`event: chunk\ndata: ${JSON.stringify({ text })}\n\n`)
}

function done() {
  return encoder.encode('event: done\ndata: {"chunks":1}\n\n')
}

async function submitSyntheticMessage() {
  fireEvent.change(screen.getByLabelText('Message'), {
    target: { value: 'Synthetic question' },
  })
  fireEvent.click(screen.getByRole('button', { name: 'Send' }))
}

afterEach(() => {
  cleanup()
  vi.restoreAllMocks()
})

describe('App', () => {
  it('shows the first chunk before a gated stream completes', async () => {
    let controller: ReadableStreamDefaultController<Uint8Array> | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(streamController) {
        controller = streamController
      },
    })
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockResolvedValueOnce(streamResponse(stream))

    render(<App />)
    await submitSyntheticMessage()

    controller?.enqueue(chunk('Fake response to: Synthetic question'))
    await waitFor(() => {
      expect(screen.getByTestId('assistant-message')).toHaveTextContent(
        'Fake response to: Synthetic question',
      )
    })
    expect(screen.getByTestId('chat-status')).toHaveTextContent('Streaming')
    expect(screen.getByTestId('chat-status')).not.toHaveTextContent('Complete')

    controller?.enqueue(done())
    controller?.close()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete')
    })
  })

  it('keeps partial text but marks an early stream end as incomplete', async () => {
    let controller: ReadableStreamDefaultController<Uint8Array> | undefined
    const stream = new ReadableStream<Uint8Array>({
      start(streamController) {
        controller = streamController
      },
    })
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockResolvedValueOnce(streamResponse(stream))

    render(<App />)
    await submitSyntheticMessage()

    controller?.enqueue(chunk('Partial fake output'))
    controller?.close()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Incomplete')
    })
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'Partial fake output',
    )
    expect(screen.getByText(/ended before the completion event/i)).toBeVisible()
  })

  it('renders Fake output as text rather than HTML', async () => {
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(chunk('<img src=x onerror=alert(1)>'))
        controller.enqueue(done())
        controller.close()
      },
    })
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockResolvedValueOnce(streamResponse(stream))

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Complete')
    })
    expect(
      screen.getByText('<img src=x onerror=alert(1)>'),
    ).toBeInTheDocument()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  it('marks a server stream error as incomplete while retaining text', async () => {
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(chunk('Partial before failure'))
        controller.enqueue(
          encoder.encode(
            'event: error\ndata: {"code":"internal_error","message":"Fake stream failed","partial":true}\n\n',
          ),
        )
        controller.close()
      },
    })
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockResolvedValueOnce(streamResponse(stream))

    render(<App />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Incomplete')
    })
    expect(screen.getByTestId('assistant-message')).toHaveTextContent(
      'Partial before failure',
    )
    expect(screen.getByText('Fake stream failed')).toBeVisible()
  })

  it('reports a timeout without claiming completion', async () => {
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(nonceResponse())
      .mockImplementationOnce(
        (_input, init) =>
          new Promise<Response>((_resolve, reject) => {
            init?.signal?.addEventListener('abort', () => {
              reject(new DOMException('Aborted', 'AbortError'))
            })
          }),
      )

    render(<App streamTimeoutMs={20} />)
    await submitSyntheticMessage()

    await waitFor(() => {
      expect(screen.getByTestId('chat-status')).toHaveTextContent('Error')
    })
    expect(screen.getByText('The Fake response timed out.')).toBeVisible()
  })
})
