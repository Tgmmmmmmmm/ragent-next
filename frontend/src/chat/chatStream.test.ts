import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  boundedErrorText,
  ChatStreamError,
  consumeChatStream,
  requestChat,
} from './chatStream'

const runId = '22222222-2222-4222-8222-222222222222'
const encoder = new TextEncoder()

afterEach(() => {
  vi.restoreAllMocks()
})

function started(sequence = 1) {
  return `event: started\ndata: ${JSON.stringify({ runId, sequence })}\n\n`
}

function chunk(sequence: number, text: string) {
  return `event: chunk\ndata: ${JSON.stringify({ runId, sequence, text })}\n\n`
}

function done(sequence: number, chunks: number, citations: unknown[] = []) {
  return `event: done\ndata: ${JSON.stringify({ runId, sequence, chunks, citations })}\n\n`
}

const citation = {
  index: 1,
  documentId: '11111111-1111-4111-8111-111111111111',
  versionId: '22222222-2222-4222-8222-222222222222',
  chunkId: '33333333-3333-4333-8333-333333333333',
  filename: 'synthetic.md',
  startOffset: 0,
  endOffset: 12,
}

function streamOf(...parts: string[]): ReadableStream<Uint8Array> {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      for (const part of parts) {
        controller.enqueue(encoder.encode(part))
      }
      controller.close()
    },
  })
}

describe('consumeChatStream', () => {
  it('accepts strict sequence while preserving UTF-8 and CRLF split boundaries', async () => {
    const raw = `event: started\r\ndata: ${JSON.stringify({ runId, sequence: 1 })}\r\n\r\n${chunk(2, 'Synthetic 😀 text').replaceAll('\n', '\r\n')}${done(3, 1).replaceAll('\n', '\r\n')}`
    const bytes = encoder.encode(raw)
    const carriageReturn = bytes.findIndex((value) => value === 13)
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(bytes.slice(0, carriageReturn + 1))
        controller.enqueue(bytes.slice(carriageReturn + 1))
        controller.close()
      },
    })
    const onChunk = vi.fn()
    const onDone = vi.fn()

    await consumeChatStream(stream, runId, { onChunk, onDone })

    expect(onChunk).toHaveBeenCalledWith('Synthetic 😀 text')
    expect(onDone).toHaveBeenCalledOnce()
  })

  it('requires started before any chunk', async () => {
    await expect(
      consumeChatStream(streamOf(chunk(1, 'partial')), runId, {
        onChunk: vi.fn(),
        onDone: vi.fn(),
      }),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })
  })

  it('rejects a done event with no output', async () => {
    await expect(
      consumeChatStream(streamOf(started(), done(2, 0)), runId, {
        onChunk: vi.fn(),
        onDone: vi.fn(),
      }),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })
  })

  it('validates citation identities, indexes and offsets fail-closed', async () => {
    const invalidCitations = [
      { ...citation, index: 0 },
      { ...citation, index: 6 },
      { ...citation, documentId: 'document-1' },
      { ...citation, startOffset: -1 },
      { ...citation, endOffset: 0 },
      [citation, citation],
    ]
    for (const invalid of invalidCitations) {
      await expect(
        consumeChatStream(
          streamOf(started(), chunk(2, 'Cited'), done(3, 1, invalid as unknown[])),
          runId,
          { onChunk: vi.fn(), onDone: vi.fn() },
        ),
      ).rejects.toMatchObject<Partial<ChatStreamError>>({
        code: 'protocol_error',
        kind: 'unknown',
      })
    }
  })

  it('rejects Run identity, sequence and chunk-count mismatches', async () => {
    await expect(
      consumeChatStream(
        streamOf(
          started(),
          `event: chunk\ndata: ${JSON.stringify({ runId, sequence: 9, text: 'bad' })}\n\n`,
        ),
        runId,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })

    await expect(
      consumeChatStream(
        streamOf(started(), chunk(2, 'valid'), done(3, 9)),
        runId,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })
  })

  it('rejects chunks beyond the fixed 32 code point boundary', async () => {
    await expect(
      consumeChatStream(
        streamOf(started(), chunk(2, 'x'.repeat(33))),
        runId,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })
  })

  it('accepts the 501-chunk boundary and rejects a 502nd', async () => {
    const maximumChunks = Array.from({ length: 501 }, (_, index) =>
      chunk(index + 2, 'x'),
    ).join('')
    const onDone = vi.fn()
    await consumeChatStream(
      streamOf(started(), maximumChunks, done(503, 501)),
      runId,
      { onChunk: vi.fn(), onDone },
    )
    expect(onDone).toHaveBeenCalledOnce()

    const tooManyChunks = Array.from({ length: 502 }, (_, index) =>
      chunk(index + 2, 'x'),
    ).join('')
    await expect(
      consumeChatStream(
        streamOf(started(), tooManyChunks, done(504, 502)),
        runId,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
      kind: 'unknown',
    })
  })

  it('treats a server error event as a failed terminal state', async () => {
    const onChunk = vi.fn()
    await expect(
      consumeChatStream(
        streamOf(
          started(),
          chunk(2, 'partial'),
          `event: error\ndata: ${JSON.stringify({ runId, sequence: 3, code: 'internal_error' })}\n\n`,
        ),
        runId,
        { onChunk, onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'internal_error',
      kind: 'failed',
      partial: true,
    })
    expect(onChunk).toHaveBeenCalledWith('partial')
  })

  it('treats EOF without a terminal event as unknown', async () => {
    await expect(
      consumeChatStream(
        streamOf(started(), chunk(2, 'partial')),
        runId,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'incomplete_stream',
      kind: 'unknown',
      partial: true,
    })
  })

  it('caps error display text at 200 code points', () => {
    const bounded = boundedErrorText('😀'.repeat(500))
    expect(Array.from(bounded)).toHaveLength(200)
    expect(bounded.endsWith('…')).toBe(true)
  })

  it('preserves an unauthorized nonce response', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(JSON.stringify({ code: 'unauthorized' }), {
        status: 401,
        headers: { 'Content-Type': 'application/problem+json' },
      }),
    )

    await expect(
      requestChat(
        {
          conversationId: '11111111-1111-4111-8111-111111111111',
          runId,
          newConversation: true,
          message: 'Synthetic expired session',
          confirmedMode: 'FAKE',
          externalProviderConfirmed: false,
          purpose: 'CHAT',
        },
        new AbortController().signal,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'unauthorized',
      kind: 'rejected',
    })
  })

  it('marks a POST network failure before Response as unknown', async () => {
    let postStarted = false
    vi.spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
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
          }),
          {
            status: 200,
            headers: { 'Content-Type': 'application/json' },
          },
        ),
      )
      .mockRejectedValueOnce(new TypeError('Synthetic network disconnect'))

    await expect(
      requestChat(
        {
          conversationId: '11111111-1111-4111-8111-111111111111',
          runId,
          newConversation: true,
          message: 'Synthetic request',
          confirmedMode: 'FAKE',
          externalProviderConfirmed: false,
          purpose: 'CHAT',
        },
        new AbortController().signal,
        {
          onPostStarted: () => {
            postStarted = true
          },
          onChunk: vi.fn(),
          onDone: vi.fn(),
        },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'request_result_unknown',
      kind: 'unknown',
    })
    expect(postStarted).toBe(true)
  })

  it('rejects before POST when the freshly fetched mode differs from the confirmed mode', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(
        JSON.stringify({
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
        }),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        },
      ),
    )

    await expect(
      requestChat(
        {
          conversationId: '11111111-1111-4111-8111-111111111111',
          runId,
          newConversation: true,
          message: 'Synthetic request',
          confirmedMode: 'FAKE',
          externalProviderConfirmed: false,
          purpose: 'CHAT',
        },
        new AbortController().signal,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'mode_changed',
      kind: 'rejected',
    })
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })

  it('rejects a Live dispatch that is not explicitly confirmed for this send', async () => {
    const fetchSpy = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
      new Response(
        JSON.stringify({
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
        }),
        {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        },
      ),
    )

    await expect(
      requestChat(
        {
          conversationId: '11111111-1111-4111-8111-111111111111',
          runId,
          newConversation: true,
          message: 'Synthetic request',
          confirmedMode: 'LIVE',
          externalProviderConfirmed: false,
          purpose: 'CHAT',
        },
        new AbortController().signal,
        { onChunk: vi.fn(), onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'external_provider_confirmation_required',
      kind: 'rejected',
    })
    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })
})
