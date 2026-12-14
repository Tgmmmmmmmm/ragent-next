import { expect, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

const chatOrigin = new URL(
  process.env.PLAYWRIGHT_BASE_URL ?? 'http://127.0.0.1:8080',
).origin

async function login(page: import('@playwright/test').Page) {
  await page.getByLabel('Username').fill('e2e-user')
  await page.getByLabel('Password').fill('synthetic-e2e-password')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.locator('button.new-chat-button')).toBeVisible()
}

async function newChat(page: import('@playwright/test').Page) {
  const [response] = await Promise.all([
    page.waitForResponse(
      (candidate) =>
        candidate.url().endsWith('/api/conversations') &&
        candidate.request().method() === 'POST',
    ),
    page.locator('button.new-chat-button').click(),
  ])
  expect(response.ok()).toBe(true)
  await expect(page.getByTestId('assistant-message')).toHaveCount(0)
}

test('streams a synthetic answer through the real Fake Chat app', async ({
  page,
}) => {
  const firstQuestion =
    'Synthetic manual question <b>not html</b> ' + 'x'.repeat(160)
  const secondQuestion = 'Synthetic follow-up question'

  const pageResponse = await page.goto('/')
  expect(pageResponse?.headers()['server']).toBe('nginx')
  await login(page)
  await newChat(page)
  await page.evaluate(() => {
    let firstChunkStatus: string | null = null
    const inspect = () => {
      const answer = document.querySelector('[data-testid="assistant-message"]')
      const status = document.querySelector('[data-testid="chat-status"]')
      if (
        firstChunkStatus === null &&
        answer?.textContent?.includes('Fake response to:')
      ) {
        firstChunkStatus = status?.textContent ?? ''
        document.documentElement.dataset.firstChunkStatus = firstChunkStatus
      }
      if (status?.textContent === 'Complete') {
        document.documentElement.dataset.streamCompleted = 'true'
      }
    }
    new MutationObserver(inspect).observe(document.body, {
      childList: true,
      characterData: true,
      subtree: true,
    })
    inspect()
  })

  await page.getByRole('textbox', { name: 'Message' }).fill(firstQuestion)
  await page.getByRole('button', { name: 'Send' }).click()

  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'Fake response to:',
  )
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  const streamOrder = await page.evaluate(() => ({
    firstChunkStatus: document.documentElement.dataset.firstChunkStatus,
    completed: document.documentElement.dataset.streamCompleted,
  }))
  expect(streamOrder.firstChunkStatus).toBe('Streaming')
  expect(streamOrder.completed).toBe('true')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'Synthetic manual question',
  )
  await expect(page.getByTestId('assistant-message').last()).not.toContainText(
    '<b>',
  )
  await expect(
    page.getByTestId('assistant-message').last().locator('b'),
  ).toHaveCount(0)

  await page.reload()
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'Synthetic manual question',
  )
  await expect(page.getByTestId('chat-status')).toHaveText('Ready')

  await page.getByRole('textbox', { name: 'Message' }).fill(secondQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message')).toHaveCount(2)
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'history=1',
  )
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'latest=Synthetic manual question',
  )

  await newChat(page)
  await expect(page.getByTestId('chat-status')).toHaveText('Ready')

  await page.getByRole('textbox', { name: 'Message' }).fill('Synthetic isolated question')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message')).toHaveCount(1)
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message')).not.toContainText(
    'history=',
  )
})

test('keeps Composer anchored and the message viewport independently scrollable', async ({
  page,
}) => {
  await page.goto('/')
  await login(page)
  await newChat(page)

  const viewport = page.getByTestId('conversation-viewport')
  const composer = page.getByTestId('composer')
  await expect(viewport).toBeVisible()
  await expect(composer).toBeVisible()
  expect(
    await viewport.evaluate((element) => getComputedStyle(element).overflowY),
  ).toBe('auto')

  const desktopBox = await composer.boundingBox()
  expect(desktopBox).not.toBeNull()
  await page
    .getByRole('textbox', { name: 'Message' })
    // Keep the synthetic stream active through the layout and Stop assertions.
    // The Fake transport emits 32 code points every 150 ms.
    .fill('Synthetic long streaming layout ' + 'x'.repeat(4_000))
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('stop-button')).toBeVisible()
  const streamingBox = await composer.boundingBox()
  expect(streamingBox).not.toBeNull()
  expect(streamingBox!.y).toBeCloseTo(desktopBox!.y, 0)

  const assistant = page.getByTestId('assistant-message').last()
  const beforeManualScroll = await assistant.textContent()
  await viewport.evaluate((element) => {
    element.scrollTop = 0
    element.dispatchEvent(new Event('scroll', { bubbles: true }))
  })
  expect(await viewport.evaluate((element) => element.scrollTop)).toBeLessThan(100)
  const manualScrollTop = await viewport.evaluate((element) => element.scrollTop)
  await expect.poll(() => assistant.textContent()).not.toBe(beforeManualScroll)
  expect(
    await viewport.evaluate((element) => element.scrollTop),
  ).toBeLessThanOrEqual(manualScrollTop + 1)

  await page.getByTestId('stop-button').click()
  await expect(page.getByTestId('chat-status')).toHaveText(
    /Cancelled|Complete/,
  )
})

test('rejects a state-changing request without a nonce', async ({
  page,
}) => {
  const response = await page.request.post('/api/chat', {
    headers: {
      Origin: chatOrigin,
      'Content-Type': 'application/json',
    },
    data: {
      conversationId: randomUUID(),
      runId: randomUUID(),
      newConversation: true,
      message: 'Synthetic negative case',
    },
  })

  expect(response.status()).toBe(403)

  const cancelResponse = await page.request.post('/api/chat/cancel', {
    headers: {
      Origin: chatOrigin,
      'Content-Type': 'application/json',
    },
    data: {
      conversationId: randomUUID(),
      runId: randomUUID(),
    },
  })

  expect(cancelResponse.status()).toBe(403)
})

test('stops visible output, returns to capacity, and continues from prior successes', async ({
  page,
}) => {
  await page.goto('/')
  await login(page)
  await newChat(page)
  await page.evaluate(() => {
    let stoppingSeen = false
    const inspect = () => {
      const status = document.querySelector('[data-testid="chat-status"]')
      if (status?.textContent === 'Stopping') {
        stoppingSeen = true
      }
      document.documentElement.dataset.stoppingSeen = String(stoppingSeen)
    }
    new MutationObserver(inspect).observe(document.body, {
      childList: true,
      characterData: true,
      subtree: true,
    })
    inspect()
  })

  const successfulQuestion = 'Synthetic successful first message'
  await page.getByRole('textbox', { name: 'Message' }).fill(successfulQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')

  const stoppedQuestion =
    'Synthetic response that should be stopped ' + 'x'.repeat(450)
  await page.getByRole('textbox', { name: 'Message' }).fill(stoppedQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'Fake response to: Synthetic response that should be stopped',
  )
  await page.getByRole('button', { name: 'Stop' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Cancelled', {
    timeout: 3_000,
  })
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'cancelled',
  )
  expect(
    await page.evaluate(
      () => document.documentElement.dataset.stoppingSeen,
    ),
  ).toBe('true')

  const continuationQuestion = 'Synthetic continuation after cancel'
  await page.getByRole('textbox', { name: 'Message' }).fill(continuationQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'history=1',
  )
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'latest=Synthetic successful first message',
  )
  await expect(page.getByTestId('assistant-message').last()).not.toContainText(
    'Synthetic response that should be stopped',
  )
})

test('rejects a request body above the ingress limit', async ({ page }) => {
  await page.goto('/')
  const status = await page.evaluate(
    async ({ origin, conversationId, runId }) => {
      const nonceResponse = await fetch('/api/chat/nonce', {
        headers: { Origin: origin },
        credentials: 'same-origin',
      })
      const nonce = (await nonceResponse.json()) as {
        headerName: string
        token: string
      }
      const response = await fetch('/api/chat', {
        method: 'POST',
        credentials: 'same-origin',
        headers: {
          Origin: origin,
          'Content-Type': 'application/json',
          [nonce.headerName]: nonce.token,
        },
        body: JSON.stringify({
          conversationId,
          runId,
          newConversation: true,
          message: 'x'.repeat(129 * 1024),
        }),
      })
      return response.status
    },
    {
      origin: chatOrigin,
      conversationId: randomUUID(),
      runId: randomUUID(),
    },
  )

  expect(status).toBe(413)
})

test('renders safe markdown, copies code, and renames a conversation', async ({
  page,
  context,
}) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write'], {
    origin: chatOrigin,
  })
  await page.goto('/')
  await login(page)
  await newChat(page)

  const markdown = [
    '**Synthetic bold answer** [unsafe](javascript:alert(1))',
    '<img src=x onerror=alert(1)>',
    '```js',
    'const synthetic = "copy me"',
    '```',
  ].join('\n')
  await page.getByRole('textbox', { name: 'Message' }).fill(markdown)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')

  const answer = page.getByTestId('assistant-message').last()
  await expect(answer.locator('strong')).toContainText('Synthetic bold answer')
  await expect(answer.locator('a[href^="javascript:"]')).toHaveCount(0)
  await expect(answer.locator('img')).toHaveCount(0)
  await answer.getByRole('button', { name: 'Copy' }).click()
  await expect(answer.getByRole('button', { name: 'Copied' })).toBeVisible()

  await page.getByRole('button', { name: 'Rename', exact: true }).click()
  await page.getByLabel('Conversation title').fill('Renamed synthetic conversation')
  await page.getByRole('button', { name: 'Save', exact: true }).click()
  await expect(
    page.getByRole('heading', { name: 'Renamed synthetic conversation' }),
  ).toBeVisible()
  await expect(
    page
      .locator('.conversation-item')
      .filter({ hasText: 'Renamed synthetic conversation' })
      .first(),
  ).toBeVisible()
})

test('isolated Playwright runner and browser cannot reach the control canary', async ({
  page,
  request,
}) => {
  const canaryUrl = process.env.RAGENT_CANARY_URL
  expect(canaryUrl).toMatch(/^http:\/\/172\.29\.0\.10:8080$/)

  const runnerReachedCanary = await request
    .get(canaryUrl!, { timeout: 3_000 })
    .then(
      () => true,
      () => false,
    )
  expect(runnerReachedCanary).toBe(false)

  await page.goto('/')
  const browserReachedCanary = await page
    .goto(canaryUrl!, { timeout: 5_000, waitUntil: 'domcontentloaded' })
    .then(
      () => true,
      () => false,
    )
  expect(browserReachedCanary).toBe(false)
})
