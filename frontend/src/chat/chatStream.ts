export type ChatNonce = {
  headerName: string
  parameterName: string
  token: string
  mode: 'FAKE' | 'STUB' | 'LIVE'
  syntheticDataOnly: boolean
  externalProviderTransmission: boolean
  provider: string
  model: string
  dataPolicy: string
  streamTimeoutMs: number
  maxInputCodePoints: number
  ragMaxQueryCodePoints: number
  maxOutputCodePoints: number
  fixtures: ChatFixture[]
}

export type ChatFixture = {
  id: string
  label: string
}

export type ChatRequest = {
  conversationId: string
  runId: string
  newConversation: boolean
  message: string
  fixtureId?: string
  confirmedMode: ChatNonce['mode']
  externalProviderConfirmed: boolean
  purpose: 'CHAT' | 'RAG'
  knowledgeBaseId?: string
}

export type ChatCitation = {
  index: number
  documentId: string
  versionId: string
  chunkId: string
  filename: string
  startOffset: number
  endOffset: number
}

export type ChatCancelRequest = {
  conversationId: string
  runId: string
}

export type ChatCancelStatus = 'SUCCEEDED' | 'CANCELLED' | 'FAILED'

export type ChatCancelResponse = ChatCancelRequest & {
  status: ChatCancelStatus
}

export type ChatStreamCallbacks = {
  onPostStarted?: () => void
  onAccepted?: () => void
  onChunk: (text: string) => void
  onDone: (usage: ChatUsage, citations: ChatCitation[]) => void
  onCancelled?: () => void
}

export type ChatUsage = {
  known: boolean
  inputTokens?: number
  outputTokens?: number
}

export type ChatStreamErrorKind = 'rejected' | 'failed' | 'unknown'

export class ChatStreamError extends Error {
  readonly code: string
  readonly kind: ChatStreamErrorKind
  readonly partial: boolean

  constructor(
    code: string,
    message: string,
    kind: ChatStreamErrorKind,
    partial = false,
  ) {
    super(message)
    this.name = 'ChatStreamError'
    this.code = code
    this.kind = kind
    this.partial = partial
  }
}

const MAX_STREAM_BYTES = 256 * 1024
const MAX_OUTPUT_CODE_POINTS = 16000
const MAX_CHUNK_CODE_POINTS = 32
const MAX_CHUNKS = 501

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

function protocolError(message: string, partial: boolean): ChatStreamError {
  return new ChatStreamError('protocol_error', message, 'unknown', partial)
}

function parseData<T>(frame: SseFrame, partial: boolean): T {
  try {
    return JSON.parse(frame.data) as T
  } catch {
    throw protocolError(
      'The Chat response contained invalid stream data.',
      partial,
    )
  }
}

function parseUsage(value: unknown, partial: boolean): ChatUsage {
  if (value === undefined) {
    return { known: false }
  }
  if (typeof value !== 'object' || value === null) {
    throw protocolError('The Chat response usage was invalid.', partial)
  }
  const usage = value as {
    known?: unknown
    inputTokens?: unknown
    outputTokens?: unknown
  }
  if (typeof usage.known !== 'boolean') {
    throw protocolError('The Chat response usage was invalid.', partial)
  }
  for (const tokenCount of [usage.inputTokens, usage.outputTokens]) {
    if (
      tokenCount !== undefined &&
      (!Number.isInteger(tokenCount) || Number(tokenCount) < 0)
    ) {
      throw protocolError('The Chat response usage was invalid.', partial)
    }
  }
  return {
    known: usage.known,
    ...(typeof usage.inputTokens === 'number'
      ? { inputTokens: usage.inputTokens }
      : {}),
    ...(typeof usage.outputTokens === 'number'
      ? { outputTokens: usage.outputTokens }
      : {}),
  }
}

function terminalMessage(code: string): string {
  if (code === 'deadline_exceeded') {
    return 'The Chat response exceeded its execution deadline.'
  }
  if (code === 'internal_error') {
    return 'The Chat response failed before completion.'
  }
  if (code === 'provider_usage_anomaly' || code === 'budget_anomaly') {
    return 'Provider usage exceeded or contradicted the reserved budget. Product Live is frozen pending maintenance review.'
  }
  if (code === 'grant_revoked' || code === 'product_budget_frozen') {
    return 'Product Live authorization is unavailable or frozen pending review.'
  }
  if (code === 'context_too_large' || code === 'request_preparation_failed') {
    return 'The current message and selected history do not fit the Provider request budget.'
  }
  return 'The Chat response failed.'
}

function validateEnvelope(
  event: string,
  data: { runId?: unknown; sequence?: unknown },
  expectedRunId: string,
  expectedSequence: number,
  partial: boolean,
) {
  if (
    data.runId !== expectedRunId ||
    !Number.isInteger(data.sequence) ||
    data.sequence !== expectedSequence
  ) {
    throw protocolError(
      `The ${event} event had an invalid Run identity or sequence.`,
      partial,
    )
  }
}

export function boundedErrorText(text: string): string {
  const codePoints = Array.from(text)
  return codePoints.length <= 200
    ? text
    : `${codePoints.slice(0, 199).join('')}…`
}

export async function consumeChatStream(
  body: ReadableStream<Uint8Array> | null,
  runId: string,
  callbacks: ChatStreamCallbacks,
): Promise<void> {
  if (body === null) {
    throw protocolError('The Chat response did not contain a stream.', false)
  }

  const reader = body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  let receivedBytes = 0
  let receivedCodePoints = 0
  let receivedChunks = 0
  let expectedSequence = 1
  let started = false
  let pendingCarriageReturn = false

  const decode = (value?: Uint8Array): string => {
    let text = decoder.decode(value, { stream: value !== undefined })
    if (pendingCarriageReturn) {
      text = `\r${text}`
      pendingCarriageReturn = false
    }
    if (text.endsWith('\r')) {
      text = text.slice(0, -1)
      pendingCarriageReturn = true
    }
    return text.replaceAll('\r\n', '\n').replaceAll('\r', '\n')
  }

  try {
    while (true) {
      const { done, value } = await reader.read()
      if (done) {
        buffer += decode()
        if (pendingCarriageReturn) {
          buffer += '\n'
          pendingCarriageReturn = false
        }
        break
      }

      receivedBytes += value.byteLength
      if (receivedBytes > MAX_STREAM_BYTES) {
        throw new ChatStreamError(
          'stream_too_large',
          'The Chat response exceeded the client stream limit.',
          'unknown',
          receivedChunks > 0,
        )
      }

      buffer += decode(value)
      let boundary = buffer.indexOf('\n\n')
      while (boundary >= 0) {
        const rawFrame = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        boundary = buffer.indexOf('\n\n')

        const frame = parseFrame(rawFrame)
        if (frame === null) {
          continue
        }

        if (frame.event === 'started') {
          if (started) {
            throw protocolError('The Chat response started twice.', false)
          }
          const event = parseData<{ runId?: unknown; sequence?: unknown }>(
            frame,
            false,
          )
          validateEnvelope(
            frame.event,
            event,
            runId,
            expectedSequence,
            false,
          )
          started = true
          expectedSequence++
        } else if (frame.event === 'chunk') {
          if (!started) {
            throw protocolError(
              'The Chat response emitted a chunk before started.',
              false,
            )
          }
          const chunk = parseData<{
            runId?: unknown
            sequence?: unknown
            text?: unknown
          }>(frame, receivedChunks > 0)
          validateEnvelope(
            frame.event,
            chunk,
            runId,
            expectedSequence,
            receivedChunks > 0,
          )
          if (typeof chunk.text !== 'string' || chunk.text.length === 0) {
            throw protocolError(
              'The Chat response contained an empty chunk.',
              receivedChunks > 0,
            )
          }
          const chunkCodePoints = Array.from(chunk.text).length
          if (
            chunkCodePoints > MAX_CHUNK_CODE_POINTS ||
            receivedChunks >= MAX_CHUNKS
          ) {
            throw protocolError(
              'The Chat response exceeded the fixed event boundary.',
              receivedChunks > 0,
            )
          }
          receivedCodePoints += chunkCodePoints
          if (receivedCodePoints > MAX_OUTPUT_CODE_POINTS) {
            throw new ChatStreamError(
              'stream_too_large',
              'The Chat response exceeded the client output limit.',
              'unknown',
              true,
            )
          }
          expectedSequence++
          receivedChunks++
          callbacks.onChunk(chunk.text)
        } else if (frame.event === 'done') {
          if (!started || receivedChunks === 0) {
            throw protocolError(
              'The Chat response completed without valid output.',
              false,
            )
          }
          const done = parseData<{
            runId?: unknown
            sequence?: unknown
            chunks?: unknown
            usage?: unknown
            citations?: unknown
          }>(frame, true)
          validateEnvelope(
            frame.event,
            done,
            runId,
            expectedSequence,
            true,
          )
          if (done.chunks !== receivedChunks) {
            throw protocolError(
              'The Chat response reported an invalid chunk count.',
              true,
            )
          }
          callbacks.onDone(
            parseUsage(done.usage, true),
            parseCitations(done.citations),
          )
          return
        } else if (frame.event === 'cancelled') {
          if (!started) {
            throw protocolError(
              'The Chat response cancelled before started.',
              false,
            )
          }
          const cancelled = parseData<{
            runId?: unknown
            sequence?: unknown
          }>(frame, receivedChunks > 0)
          validateEnvelope(
            frame.event,
            cancelled,
            runId,
            expectedSequence,
            receivedChunks > 0,
          )
          callbacks.onCancelled?.()
          return
        } else if (frame.event === 'error') {
          if (!started) {
            throw protocolError(
              'The Chat response failed before started.',
              false,
            )
          }
          const error = parseData<{
            runId?: unknown
            sequence?: unknown
            code?: unknown
          }>(frame, receivedChunks > 0)
          validateEnvelope(
            frame.event,
            error,
            runId,
            expectedSequence,
            receivedChunks > 0,
          )
          const code =
            typeof error.code === 'string'
              ? error.code
              : 'internal_error'
          throw new ChatStreamError(
            code,
            terminalMessage(code),
            'failed',
            receivedChunks > 0,
          )
        } else {
          throw protocolError(
            `Unknown stream event: ${frame.event}`,
            receivedChunks > 0,
          )
        }
      }

      if (buffer.length > MAX_STREAM_BYTES) {
        throw new ChatStreamError(
          'stream_too_large',
          'The Chat response frame exceeded the client limit.',
          'unknown',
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
    'The response ended before a valid terminal event.',
    'unknown',
    receivedChunks > 0,
  )
}

function parseCitations(value: unknown): ChatCitation[] {
  if (!Array.isArray(value)) {
    throw protocolError('The Chat response contained invalid citations.', true)
  }
  const indexes = new Set<number>()
  const uuid =
    /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i
  return value.map((item) => {
    const citation = item as Partial<ChatCitation>
    if (
      typeof item !== 'object' ||
      item === null ||
      !Number.isInteger(citation.index) ||
      citation.index! < 1 ||
      citation.index! > 5 ||
      indexes.has(citation.index!) ||
      typeof citation.documentId !== 'string' ||
      !uuid.test(citation.documentId) ||
      typeof citation.versionId !== 'string' ||
      !uuid.test(citation.versionId) ||
      typeof citation.chunkId !== 'string' ||
      !uuid.test(citation.chunkId) ||
      typeof citation.filename !== 'string' ||
      citation.filename.trim() === '' ||
      citation.filename.length > 255 ||
      !Number.isInteger(citation.startOffset) ||
      citation.startOffset! < 0 ||
      !Number.isInteger(citation.endOffset) ||
      citation.endOffset! <= citation.startOffset!
    ) {
      throw protocolError('The Chat response contained invalid citations.', true)
    }
    indexes.add(citation.index!)
    return {
      index: citation.index!,
      documentId: citation.documentId,
      versionId: citation.versionId,
      chunkId: citation.chunkId,
      filename: citation.filename,
      startOffset: citation.startOffset!,
      endOffset: citation.endOffset!,
    }
  })
}

function rejectedMessage(status: number, code: string | null): string {
  if (code === 'budget_exhausted') {
    return 'The model budget is insufficient. Ask the local maintainer to renew the authorization.'
  }
  if (code === 'grant_revoked' || code === 'grant_mismatch') {
    return 'The model authorization is invalid or unavailable.'
  }
  if (code === 'grant_expired') {
    return 'The model authorization has expired.'
  }
  if (code === 'grant_not_active') {
    return 'The model authorization is not active yet.'
  }
  if (code === 'product_budget_frozen') {
    return 'Product Live is frozen pending explicit budget anomaly review.'
  }
  if (
    code === 'mode_confirmation_required' ||
    code === 'external_provider_confirmation_required' ||
    code === 'mode_confirmation_mismatch'
  ) {
    return 'The current Chat mode confirmation is missing or no longer valid. Reload and confirm again.'
  }
  if (code === 'context_too_large') {
    return 'The current message and system prompt exceed the model context budget.'
  }
  if (code === 'history_limit' || code === 'turn_limit' || code === 'run_limit') {
    return 'This conversation has reached a storage limit. Start a new chat or use the documented maintenance workflow.'
  }
  if (code === 'capacity_exhausted') {
    return 'The local chat capacity is exhausted. Use the documented maintenance workflow before retrying.'
  }
  if (typeof code === 'string' && code.startsWith('idempotency')) {
    return 'This Run ID is already bound to another request.'
  }
  if (code === 'duplicate_run') {
    return 'This Run has already been submitted.'
  }
  if (status === 403) {
    return 'The local request was rejected by security checks.'
  }
  if (status === 404) {
    return 'The conversation no longer exists. Start a new chat.'
  }
  if (status === 409) {
    return 'The conversation cannot accept this request.'
  }
  if (status === 413) {
    return 'The message request is too large.'
  }
  if (status === 429) {
    return 'Local chat capacity is full. Try again later.'
  }
  if (status === 503) {
    return 'The local Chat is temporarily unavailable.'
  }
  return `The local request was rejected (${status}).`
}

async function responseProblem(response: Response): Promise<{
  code: string | null
  message: string
}> {
  let code: string | null = null
  try {
    const problem = (await response.json()) as { code?: unknown }
    if (
      typeof problem.code === 'string' &&
      /^[a-z][a-z0-9_]{0,63}$/.test(problem.code)
    ) {
      code = problem.code
    }
  } catch {
    // Response details are intentionally replaced by a bounded local message.
  }
  return {
    code,
    message: boundedErrorText(rejectedMessage(response.status, code)),
  }
}

async function requestNonce(signal: AbortSignal): Promise<ChatNonce> {
  const response = await fetch('/api/chat/nonce', {
    cache: 'no-store',
    credentials: 'same-origin',
    headers: { Accept: 'application/json' },
    signal,
  })
  if (!response.ok) {
    const problem = await responseProblem(response)
    throw new ChatStreamError(
      response.status === 401 ? 'unauthorized' : 'nonce_failed',
      problem.message,
      'rejected',
    )
  }

  const nonce = (await response.json()) as Partial<ChatNonce>
  if (
    typeof nonce.headerName !== 'string' ||
    typeof nonce.parameterName !== 'string' ||
    typeof nonce.token !== 'string' ||
    !['FAKE', 'STUB', 'LIVE'].includes(nonce.mode ?? '') ||
    typeof nonce.syntheticDataOnly !== 'boolean' ||
    typeof nonce.externalProviderTransmission !== 'boolean' ||
    typeof nonce.provider !== 'string' ||
    typeof nonce.model !== 'string' ||
    typeof nonce.dataPolicy !== 'string' ||
    !Number.isInteger(nonce.streamTimeoutMs) ||
    Number(nonce.streamTimeoutMs) <= 0 ||
    !Number.isInteger(nonce.maxInputCodePoints) ||
    Number(nonce.maxInputCodePoints) <= 0 ||
    !Number.isInteger(nonce.ragMaxQueryCodePoints) ||
    Number(nonce.ragMaxQueryCodePoints) <= 0 ||
    Number(nonce.ragMaxQueryCodePoints) > Number(nonce.maxInputCodePoints) ||
    !Number.isInteger(nonce.maxOutputCodePoints) ||
    Number(nonce.maxOutputCodePoints) <= 0 ||
    !Array.isArray(nonce.fixtures) ||
    nonce.fixtures.some(
      (fixture) =>
        typeof fixture?.id !== 'string' ||
        typeof fixture?.label !== 'string',
    )
  ) {
    throw new ChatStreamError(
      'nonce_failed',
      'The local request nonce was invalid.',
      'rejected',
    )
  }
  return nonce as ChatNonce
}

export async function requestChatConfig(
  signal: AbortSignal,
): Promise<ChatNonce> {
  return requestNonce(signal)
}

export async function requestChat(
  request: ChatRequest,
  signal: AbortSignal,
  callbacks: ChatStreamCallbacks,
): Promise<void> {
  const nonce = await requestNonce(signal)
  if (nonce.mode !== request.confirmedMode) {
    throw new ChatStreamError(
      'mode_changed',
      'The Chat mode changed before this request was sent. Reload and confirm again.',
      'rejected',
    )
  }
  if (nonce.mode === 'LIVE' && !request.externalProviderConfirmed) {
    throw new ChatStreamError(
      'external_provider_confirmation_required',
      'Live requests require explicit confirmation for this send.',
      'rejected',
    )
  }
  if (nonce.mode !== 'LIVE' && request.externalProviderConfirmed) {
    throw new ChatStreamError(
      'mode_confirmation_mismatch',
      'External Provider confirmation does not match the current Chat mode.',
      'rejected',
    )
  }

  let postStarted = false
  let response: Response
  try {
    postStarted = true
    callbacks.onPostStarted?.()
    response = await fetch('/api/chat', {
      method: 'POST',
      cache: 'no-store',
      credentials: 'same-origin',
      headers: {
        Accept: 'text/event-stream',
        'Content-Type': 'application/json',
        [nonce.headerName]: nonce.token,
      },
      body: JSON.stringify(request),
      signal,
    })
  } catch (caught) {
    if (!postStarted) {
      throw caught
    }
    throw new ChatStreamError(
      'request_result_unknown',
      caught instanceof DOMException && caught.name === 'AbortError'
        ? 'The request timed out after it was sent; its result is unknown.'
        : 'The request was sent, but its result is unknown.',
      'unknown',
    )
  }
  if (!response.ok) {
    const problem = await responseProblem(response)
    throw new ChatStreamError(
      response.status === 401 ? 'unauthorized' : 'request_rejected',
      problem.message,
      'rejected',
    )
  }

  callbacks.onAccepted?.()
  if (
    !response.headers.get('Content-Type')?.startsWith('text/event-stream')
  ) {
    throw new ChatStreamError(
      'protocol_error',
      'The server did not return an event stream.',
      'unknown',
    )
  }

  await consumeChatStream(response.body, request.runId, callbacks)
}

export async function requestCancel(
  request: ChatCancelRequest,
  signal: AbortSignal,
): Promise<ChatCancelResponse> {
  const nonce = await requestNonce(signal)
  const response = await fetch('/api/chat/cancel', {
    method: 'POST',
    cache: 'no-store',
    credentials: 'same-origin',
    headers: {
      Accept: 'application/json',
      'Content-Type': 'application/json',
      [nonce.headerName]: nonce.token,
    },
    body: JSON.stringify(request),
    signal,
  })
  if (!response.ok) {
    const problem = await responseProblem(response)
    if (response.status === 401) {
      throw new ChatStreamError(
        'unauthorized',
        'The local session has expired.',
        'rejected',
      )
    }
    throw new ChatStreamError(
      'cancel_rejected',
      `The Stop request did not return a known result. ${problem.message}`,
      'unknown',
    )
  }

  const body = await response.text()
  if (new TextEncoder().encode(body).byteLength > 2 * 1024) {
    throw new ChatStreamError(
      'cancel_protocol_error',
      'The Stop response was too large.',
      'unknown',
    )
  }
  let canceled: Partial<ChatCancelResponse>
  try {
    canceled = JSON.parse(body) as Partial<ChatCancelResponse>
  } catch {
    throw new ChatStreamError(
      'cancel_protocol_error',
      'The Stop response was invalid.',
      'unknown',
    )
  }
  if (
    canceled.conversationId !== request.conversationId ||
    canceled.runId !== request.runId ||
    !['SUCCEEDED', 'CANCELLED', 'FAILED'].includes(canceled.status ?? '')
  ) {
    throw new ChatStreamError(
      'cancel_protocol_error',
      'The Stop response had an invalid Run identity or status.',
      'unknown',
    )
  }
  return canceled as ChatCancelResponse
}
