import { useEffect, useRef, useState, type FormEvent } from 'react'
import './App.css'
import {
  boundedErrorText,
  ChatStreamError,
  requestChat,
} from './chat/chatStream'

type ChatStatus =
  | 'idle'
  | 'streaming'
  | 'complete'
  | 'failed'
  | 'cancelled'
  | 'rejected'
  | 'unknown'

type MessageState = 'streaming' | 'complete' | 'failed' | 'cancelled' | 'unknown'

type DisplayMessage = {
  id: string
  role: 'user' | 'assistant'
  text: string
  state?: MessageState
}

type AppProps = {
  streamTimeoutMs?: number
}

const STATUS_LABELS: Record<ChatStatus, string> = {
  idle: 'Ready',
  streaming: 'Streaming',
  complete: 'Complete',
  failed: 'Failed',
  cancelled: 'Cancelled',
  rejected: 'Rejected',
  unknown: 'Unknown',
}

function createUuid(): string {
  if (typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6] & 0x0f) | 0x40
  bytes[8] = (bytes[8] & 0x3f) | 0x80
  const hex = Array.from(bytes, (value) => value.toString(16).padStart(2, '0'))
  return [
    hex.slice(0, 4).join(''),
    hex.slice(4, 6).join(''),
    hex.slice(6, 8).join(''),
    hex.slice(8, 10).join(''),
    hex.slice(10).join(''),
  ].join('-')
}

function App({ streamTimeoutMs = 15_000 }: AppProps) {
  const [message, setMessage] = useState('')
  const [messages, setMessages] = useState<DisplayMessage[]>([])
  const [status, setStatus] = useState<ChatStatus>('idle')
  const [error, setError] = useState('')
  const conversationIdRef = useRef(createUuid())
  const newConversationRef = useRef(true)
  const activeRunRef = useRef<string | null>(null)
  const controllerRef = useRef<AbortController | null>(null)
  const timeoutRef = useRef<number | null>(null)
  const isStreaming = status === 'streaming'
  const mustStartNewChat = status === 'unknown'
  const messageLength = Array.from(message).length

  useEffect(
    () => () => {
      controllerRef.current?.abort()
      if (timeoutRef.current !== null) {
        window.clearTimeout(timeoutRef.current)
      }
    },
    [],
  )

  function updateMessage(value: string) {
    if (Array.from(value).length <= 500) {
      setMessage(value)
    }
  }

  function updateAssistant(runId: string, update: Partial<DisplayMessage>) {
    if (activeRunRef.current !== runId) {
      return
    }
    setMessages((current) =>
      current.map((item) =>
        item.id === `${runId}-assistant` ? { ...item, ...update } : item,
      ),
    )
  }

  function removePendingRun(runId: string) {
    setMessages((current) =>
      current.filter(
        (item) =>
          item.id !== `${runId}-user` &&
          item.id !== `${runId}-assistant`,
      ),
    )
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const trimmed = message.trim()
    if (
      trimmed.length === 0 ||
      isStreaming ||
      mustStartNewChat ||
      activeRunRef.current !== null
    ) {
      return
    }

    const runId = createUuid()
    const requestConversationId = conversationIdRef.current
    const startsConversation = newConversationRef.current
    const controller = new AbortController()
    activeRunRef.current = runId
    controllerRef.current = controller
    let accepted = false
    let postStarted = false

    setMessage('')
    setError('')
    setStatus('streaming')
    setMessages((current) => [
      ...current,
      {
        id: `${runId}-user`,
        role: 'user',
        text: trimmed,
      },
      {
        id: `${runId}-assistant`,
        role: 'assistant',
        text: '',
        state: 'streaming',
      },
    ])

    timeoutRef.current = window.setTimeout(
      () => controller.abort(),
      streamTimeoutMs,
    )

    try {
      await requestChat(
        {
          conversationId: requestConversationId,
          runId,
          newConversation: startsConversation,
          message: trimmed,
        },
        controller.signal,
        {
          onPostStarted: () => {
            postStarted = true
          },
          onAccepted: () => {
            accepted = true
            newConversationRef.current = false
          },
          onChunk: (chunk) => {
            if (activeRunRef.current !== runId) {
              return
            }
            setMessages((current) =>
              current.map((item) =>
                item.id === `${runId}-assistant`
                  ? { ...item, text: item.text + chunk }
                  : item,
              ),
            )
          },
          onDone: () => {
            updateAssistant(runId, { state: 'complete' })
            if (activeRunRef.current === runId) {
              setStatus('complete')
            }
          },
          onCancelled: () => {
            updateAssistant(runId, { state: 'cancelled' })
            if (activeRunRef.current === runId) {
              setStatus('cancelled')
            }
          },
        },
      )
    } catch (caught) {
      if (activeRunRef.current !== runId) {
        return
      }
      if (caught instanceof DOMException && caught.name === 'AbortError') {
        const kind = accepted || postStarted ? 'unknown' : 'rejected'
        setError(
          boundedErrorText(
            kind === 'unknown'
              ? 'The request timed out after it was sent; its result is unknown.'
              : 'The request timed out before the server accepted it.',
          ),
        )
        setStatus(kind)
        if (kind === 'unknown') {
          updateAssistant(runId, { state: 'unknown' })
        } else {
          removePendingRun(runId)
        }
      } else if (caught instanceof ChatStreamError) {
        setError(boundedErrorText(caught.message))
        setStatus(caught.kind)
        if (caught.kind === 'rejected') {
          removePendingRun(runId)
        } else {
          updateAssistant(runId, {
            state: caught.kind === 'failed' ? 'failed' : 'unknown',
          })
        }
      } else {
        const kind = accepted || postStarted ? 'unknown' : 'rejected'
        setError(
          boundedErrorText(
            kind === 'unknown'
              ? 'The request result is unknown. Start a new chat before sending again.'
              : 'The local request could not be sent.',
          ),
        )
        setStatus(kind)
        if (kind === 'unknown') {
          updateAssistant(runId, { state: 'unknown' })
        } else {
          removePendingRun(runId)
        }
      }
    } finally {
      if (activeRunRef.current === runId) {
        activeRunRef.current = null
      }
      if (controllerRef.current === controller) {
        controllerRef.current = null
      }
      if (timeoutRef.current !== null) {
        window.clearTimeout(timeoutRef.current)
        timeoutRef.current = null
      }
    }
  }

  function startNewChat() {
    if (isStreaming) {
      return
    }
    controllerRef.current?.abort()
    controllerRef.current = null
    activeRunRef.current = null
    conversationIdRef.current = createUuid()
    newConversationRef.current = true
    setMessages([])
    setMessage('')
    setError('')
    setStatus('idle')
  }

  return (
    <main>
      <header className="page-header">
        <p className="eyebrow">Ragent Next · Fake only</p>
        <h1>Local Chat</h1>
        <p>
          Ask synthetic questions in a temporary local conversation. Refreshing
          the page or starting a new chat creates a fresh context.
        </p>
      </header>

      <section className="chat-panel" aria-label="Fake Chat">
        <form onSubmit={submit}>
          <label htmlFor="message">Message</label>
          <textarea
            id="message"
            value={message}
            onChange={(event) => updateMessage(event.target.value)}
            placeholder="Try: Summarize the purpose of this project"
            rows={4}
            disabled={isStreaming}
          />
          <div className="form-footer">
            <span className="character-count">{messageLength} / 500</span>
            <div className="button-row">
              <button
                type="button"
                className="secondary-button"
                onClick={startNewChat}
                disabled={isStreaming}
              >
                New chat
              </button>
              <button
                type="submit"
                disabled={
                  isStreaming ||
                  mustStartNewChat ||
                  message.trim() === ''
                }
              >
                {isStreaming ? 'Waiting…' : 'Send'}
              </button>
            </div>
          </div>
        </form>

        {messages.length > 0 && (
          <div className="conversation" aria-live="polite">
            {messages.map((item) => (
              <article
                key={item.id}
                className={`message ${item.role}-message message-${item.state ?? 'complete'}`}
                data-testid={
                  item.role === 'assistant' ? 'assistant-message' : undefined
                }
              >
                <span className="message-role">
                  {item.role === 'user' ? 'You' : 'Fake'}
                </span>
                <p>
                  {item.text ||
                    (item.state === 'streaming'
                      ? 'Waiting for the first chunk…'
                      : '')}
                </p>
                {item.role === 'assistant' && item.state !== 'streaming' && (
                  <span className="message-state">{item.state}</span>
                )}
              </article>
            ))}
          </div>
        )}

        <div className="status-row">
          <span
            className={`status status-${status}`}
            data-testid="chat-status"
            role="status"
          >
            {STATUS_LABELS[status]}
          </span>
          {error !== '' && <span className="error-message">{error}</span>}
        </div>
      </section>
    </main>
  )
}

export default App
