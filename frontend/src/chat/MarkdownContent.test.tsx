import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { MarkdownContent } from './MarkdownContent'

afterEach(() => {
  vi.restoreAllMocks()
})

describe('MarkdownContent', () => {
  it('renders safe markdown while discarding raw HTML', () => {
    const { container } = render(
      <MarkdownContent text={'**bold** <script>window.pwned = true</script>'} />,
    )

    expect(screen.getByText('bold').tagName).toBe('STRONG')
    expect(container.querySelector('script')).toBeNull()
    expect((window as { pwned?: boolean }).pwned).toBeUndefined()
  })

  it('does not create dangerous links or load external images automatically', () => {
    const { container } = render(
      <MarkdownContent
        text={
          '[unsafe](javascript:alert(1)) ![remote](https://example.com/image.png)'
        }
      />,
    )

    expect(container.querySelector('a[href^="javascript:"]')).toBeNull()
    expect(container.querySelector('img')).toBeNull()
    expect(
      screen.getByRole('link', { name: 'Open image link' }).getAttribute('href'),
    ).toBe('https://example.com/image.png')
  })

  it('copies fenced code with the browser clipboard API', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText },
    })
    render(<MarkdownContent text={'```js\nconst value = 1 < 2\n```'} />)

    fireEvent.click(screen.getByRole('button', { name: 'Copy' }))

    await waitFor(() => expect(writeText).toHaveBeenCalledWith('const value = 1 < 2\n'))
    expect(screen.getByRole('button', { name: 'Copied' })).toBeVisible()
  })
})
