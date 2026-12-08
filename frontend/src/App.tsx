import { useState, type FormEvent } from 'react'
import './App.css'
import { ChatStreamError, requestChat } from './chat/chatStream'

type ChatStatus = 'idle' | 'streaming' | 'complete' | 'incomplete' | 'error'

type AppProps = {
  streamTimeoutMs?: number
}

const STATUS_LABELS: Record<ChatStatus, string> = {
  idle: 'Ready',
  streaming: 'Streaming',
  complete: 'Complete',
  incomplete: 'Incomplete',
  error: 'Error',
}

function App({ streamTimeoutMs = 15_000 }: AppProps) {
  const [message, setMessage] = useState('')
  const [question, setQuestion] = useState('')
  const [answer, setAnswer] = useState('')
  const [status, setStatus] = useState<ChatStatus>('idle')
  const [error, setError] = useState('')

  const isStreaming = status === 'streaming'
  const messageLength = Array.from(message).length

  function updateMessage(value: string) {
    if (Array.from(value).length <= 500) {
      setMessage(value)
    }
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const trimmed = message.trim()
    if (trimmed.length === 0 || isStreaming) {
      return
    }

    const controller = new AbortController()
    const timeout = window.setTimeout(
      () => controller.abort(),
      streamTimeoutMs,
    )
    let receivedChunks = 0

    setQuestion(trimmed)
    setAnswer('')
    setError('')
    setStatus('streaming')

    try {
      await requestChat(trimmed, controller.signal, {
        onChunk: (chunk) => {
          receivedChunks++
          setAnswer((current) => current + chunk)
        },
        onDone: () => {
          setStatus('complete')
        },
      })
      if (receivedChunks > 0) {
        setStatus('complete')
      }
    } catch (caught) {
      if (caught instanceof DOMException && caught.name === 'AbortError') {
        setError('The Fake response timed out.')
      } else if (caught instanceof ChatStreamError) {
        setError(caught.message)
      } else {
        setError('The Fake response could not be completed.')
      }
      setStatus(receivedChunks > 0 ? 'incomplete' : 'error')
    } finally {
      window.clearTimeout(timeout)
    }
  }

  return (
    <main>
      <header className="page-header">
        <p className="eyebrow">Ragent Next · Fake only</p>
        <h1>First Chat</h1>
        <p>
          Ask one synthetic question. The local Fake responds incrementally and
          never calls an external model.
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
            <button type="submit" disabled={isStreaming || message.trim() === ''}>
              {isStreaming ? 'Waiting…' : 'Send'}
            </button>
          </div>
        </form>

        {question !== '' && (
          <div className="conversation" aria-live="polite">
            <article className="message user-message">
              <span className="message-role">You</span>
              <p>{question}</p>
            </article>
            <article
              className="message assistant-message"
              data-testid="assistant-message"
            >
              <span className="message-role">Fake</span>
              <p>{answer || (isStreaming ? 'Waiting for the first chunk…' : '')}</p>
            </article>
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
