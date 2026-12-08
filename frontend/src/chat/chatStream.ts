export type ChatNonce = {
  headerName: string
  parameterName: string
  token: string
}

export type ChatStreamCallbacks = {
  onChunk: (text: string) => void
  onDone: () => void
}

export class ChatStreamError extends Error {
  readonly code: string
  readonly partial: boolean

  constructor(code: string, message: string, partial = false) {
    super(message)
    this.name = 'ChatStreamError'
    this.code = code
    this.partial = partial
  }
}

const MAX_STREAM_BYTES = 32 * 1024
const MAX_OUTPUT_CODE_POINTS = 2000

type SseFrame = {
  event: string
  data: string
}

function parseFrame(frame: string): SseFrame | null {
  let event = 'message'
  const data: string[] = []

  for (const line of frame.split('\n')) {
    if (line === '' || line.startsWith(':')) {
      continue
    }
    const separator = line.indexOf(':')
    const field = separator === -1 ? line : line.slice(0, separator)
    let value = separator === -1 ? '' : line.slice(separator + 1)
    if (value.startsWith(' ')) {
      value = value.slice(1)
    }
    if (field === 'event') {
      event = value
    } else if (field === 'data') {
      data.push(value)
    }
  }

  return data.length === 0 ? null : { event, data: data.join('\n') }
}

function parseData<T>(frame: SseFrame, partial: boolean): T {
  try {
    return JSON.parse(frame.data) as T
  } catch {
    throw new ChatStreamError(
      'protocol_error',
      'The Fake response contained invalid stream data.',
      partial,
    )
  }
}

export async function consumeChatStream(
  body: ReadableStream<Uint8Array> | null,
  callbacks: ChatStreamCallbacks,
): Promise<void> {
  if (body === null) {
    throw new ChatStreamError(
      'protocol_error',
      'The Fake response did not contain a stream.',
    )
  }

  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let receivedBytes = 0
  let receivedCodePoints = 0
  let receivedChunks = 0

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) {
        break
      }

      receivedBytes += value.byteLength
      if (receivedBytes > MAX_STREAM_BYTES) {
        throw new ChatStreamError(
          'stream_too_large',
          'The Fake response exceeded the client stream limit.',
          receivedChunks > 0,
        )
      }

      buffer += decoder.decode(value, { stream: true }).replaceAll('\r\n', '\n')
      let boundary = buffer.indexOf('\n\n')
      while (boundary >= 0) {
        const rawFrame = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        boundary = buffer.indexOf('\n\n')

        const frame = parseFrame(rawFrame)
        if (frame === null) {
          continue
        }

        if (frame.event === 'chunk') {
          const chunk = parseData<{ sequence?: unknown; text?: unknown }>(
            frame,
            receivedChunks > 0,
          )
          if (typeof chunk.text !== 'string' || chunk.text.length === 0) {
            throw new ChatStreamError(
              'protocol_error',
              'The Fake response contained an empty chunk.',
              receivedChunks > 0,
            )
          }

          receivedCodePoints += Array.from(chunk.text).length
          if (receivedCodePoints > MAX_OUTPUT_CODE_POINTS) {
            throw new ChatStreamError(
              'stream_too_large',
              'The Fake response exceeded the client output limit.',
              true,
            )
          }
          receivedChunks++
          callbacks.onChunk(chunk.text)
        } else if (frame.event === 'done') {
          if (receivedChunks === 0) {
            throw new ChatStreamError(
              'empty_output',
              'The Fake response completed without output.',
            )
          }
          callbacks.onDone()
          return
        } else if (frame.event === 'error') {
          const error = parseData<{
            code?: unknown
            message?: unknown
            partial?: unknown
          }>(frame, receivedChunks > 0)
          throw new ChatStreamError(
            typeof error.code === 'string' ? error.code : 'stream_error',
            typeof error.message === 'string'
              ? error.message
              : 'The Fake response failed.',
            receivedChunks > 0 || error.partial === true,
          )
        } else {
          throw new ChatStreamError(
            'protocol_error',
            `Unknown stream event: ${frame.event}`,
            receivedChunks > 0,
          )
        }
      }

      if (buffer.length > MAX_STREAM_BYTES) {
        throw new ChatStreamError(
          'stream_too_large',
          'The Fake response frame exceeded the client limit.',
          receivedChunks > 0,
        )
      }
    }
  } finally {
    try {
      await reader.cancel()
    } catch {
      // The stream may already be closed or cancelled by the caller.
    }
    reader.releaseLock()
  }

  throw new ChatStreamError(
    'incomplete_stream',
    'The response ended before the completion event.',
    receivedChunks > 0,
  )
}

async function responseError(response: Response): Promise<string> {
  try {
    const problem = (await response.json()) as {
      detail?: unknown
      title?: unknown
    }
    if (typeof problem.detail === 'string') {
      return problem.detail
    }
    if (typeof problem.title === 'string') {
      return problem.title
    }
  } catch {
    // The fallback below intentionally avoids exposing raw response content.
  }
  return `Request failed with status ${response.status}.`
}

export async function requestChat(
  message: string,
  signal: AbortSignal,
  callbacks: ChatStreamCallbacks,
): Promise<void> {
  const nonceResponse = await fetch('/api/chat/nonce', {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
    signal,
  })
  if (!nonceResponse.ok) {
    throw new ChatStreamError(
      'nonce_failed',
      await responseError(nonceResponse),
    )
  }

  const nonce = (await nonceResponse.json()) as Partial<ChatNonce>
  if (
    typeof nonce.headerName !== 'string' ||
    typeof nonce.parameterName !== 'string' ||
    typeof nonce.token !== 'string'
  ) {
    throw new ChatStreamError(
      'nonce_failed',
      'The local request nonce was invalid.',
    )
  }

  const response = await fetch('/api/chat', {
    method: 'POST',
    cache: 'no-store',
    credentials: 'same-origin',
    headers: {
      Accept: 'text/event-stream',
      'Content-Type': 'application/json',
      [nonce.headerName]: nonce.token,
    },
    body: JSON.stringify({ message }),
    signal,
  })
  if (!response.ok) {
    throw new ChatStreamError(
      'request_failed',
      await responseError(response),
    )
  }
  if (
    !response.headers.get('Content-Type')?.startsWith('text/event-stream')
  ) {
    throw new ChatStreamError(
      'protocol_error',
      'The server did not return an event stream.',
    )
  }

  await consumeChatStream(response.body, callbacks)
}
