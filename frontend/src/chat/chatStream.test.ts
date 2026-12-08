import { describe, expect, it, vi } from 'vitest'
import { ChatStreamError, consumeChatStream } from './chatStream'

const encoder = new TextEncoder()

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
  it('rejects a done event with no output', async () => {
    await expect(
      consumeChatStream(streamOf('event: done\ndata: {}\n\n'), {
        onChunk: vi.fn(),
        onDone: vi.fn(),
      }),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'empty_output',
    })
  })

  it('rejects an error event and preserves partial status', async () => {
    const onChunk = vi.fn()
    await expect(
      consumeChatStream(
        streamOf(
          'event: chunk\ndata: {"text":"partial"}\n\n',
          'event: error\ndata: {"code":"internal_error","message":"failed","partial":true}\n\n',
        ),
        { onChunk, onDone: vi.fn() },
      ),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'internal_error',
      partial: true,
    })
    expect(onChunk).toHaveBeenCalledWith('partial')
  })

  it('cancels the underlying stream when an error event ends consumption', async () => {
    let cancelled = false
    const stream = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(
          encoder.encode(
            'event: error\ndata: {"code":"internal_error","message":"failed"}\n\n',
          ),
        )
      },
      cancel() {
        cancelled = true
      },
    })

    await expect(
      consumeChatStream(stream, {
        onChunk: vi.fn(),
        onDone: vi.fn(),
      }),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'internal_error',
    })
    expect(cancelled).toBe(true)
  })

  it('rejects unknown events instead of silently succeeding', async () => {
    await expect(
      consumeChatStream(streamOf('event: mystery\ndata: {}\n\n'), {
        onChunk: vi.fn(),
        onDone: vi.fn(),
      }),
    ).rejects.toMatchObject<Partial<ChatStreamError>>({
      code: 'protocol_error',
    })
  })
})
