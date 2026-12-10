import {
  Children,
  isValidElement,
  useEffect,
  useState,
  type ReactNode,
} from 'react'
import ReactMarkdown, { type Components } from 'react-markdown'

type MarkdownContentProps = {
  text: string
}

function safeExternalUrl(value: unknown): string | null {
  if (typeof value !== 'string' || value === '') {
    return null
  }
  try {
    const url = new URL(value, 'https://ragent.invalid')
    return url.protocol === 'https:' || url.protocol === 'http:'
      ? value
      : null
  } catch {
    return null
  }
}

function nodeText(node: ReactNode): string {
  if (typeof node === 'string' || typeof node === 'number') {
    return String(node)
  }
  if (Array.isArray(node)) {
    return node.map(nodeText).join('')
  }
  if (isValidElement<{ children?: ReactNode }>(node)) {
    return nodeText(node.props.children)
  }
  return ''
}

function CodeBlock({ children }: { children?: ReactNode }) {
  const [copied, setCopied] = useState(false)
  const first = Children.toArray(children)[0]
  const code = isValidElement<{ className?: string; children?: ReactNode }>(first)
    ? first
    : null
  const value = nodeText(code?.props.children ?? children)
  const language = code?.props.className?.match(/(?:^|\s)language-([\w-]+)/)?.[1]

  useEffect(() => {
    if (!copied) {
      return
    }
    const timeout = window.setTimeout(() => setCopied(false), 1500)
    return () => window.clearTimeout(timeout)
  }, [copied])

  async function copyCode() {
    try {
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(value)
      } else {
        const textarea = document.createElement('textarea')
        textarea.value = value
        textarea.setAttribute('readonly', '')
        textarea.style.position = 'fixed'
        textarea.style.opacity = '0'
        document.body.append(textarea)
        textarea.select()
        const copiedToSelection = document.execCommand('copy')
        textarea.remove()
        if (!copiedToSelection) {
          throw new Error('Browser copy command was rejected')
        }
      }
      setCopied(true)
    } catch {
      setCopied(false)
    }
  }

  return (
    <div className="code-block">
      <div className="code-toolbar">
        <span>{language ?? 'code'}</span>
        <button
          type="button"
          className="code-copy"
          onClick={() => void copyCode()}
        >
          {copied ? 'Copied' : 'Copy'}
        </button>
      </div>
      <pre>{children}</pre>
    </div>
  )
}

const components: Components = {
  a: ({ href, children }) => {
    const safeHref = safeExternalUrl(href)
    return safeHref === null ? (
      <span>{children}</span>
    ) : (
      <a href={safeHref} target="_blank" rel="noreferrer noopener">
        {children}
      </a>
    )
  },
  img: ({ src, alt }) => {
    const safeHref = safeExternalUrl(src)
    return (
      <span className="blocked-image">
        Image not loaded{alt ? `: ${alt}` : ''}
        {safeHref !== null && (
          <>
            {' '}
            <a href={safeHref} target="_blank" rel="noreferrer noopener">
              Open image link
            </a>
          </>
        )}
      </span>
    )
  },
  pre: ({ children }) => <CodeBlock>{children}</CodeBlock>,
}

export function MarkdownContent({ text }: MarkdownContentProps) {
  return (
    <div className="markdown-content">
      <ReactMarkdown
        components={components}
        skipHtml
        urlTransform={(url) => safeExternalUrl(url) ?? ''}
      >
        {text}
      </ReactMarkdown>
    </div>
  )
}
