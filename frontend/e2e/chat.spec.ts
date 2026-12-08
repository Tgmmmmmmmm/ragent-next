import { expect, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'

const chatOrigin = new URL(
  process.env.PLAYWRIGHT_BASE_URL ?? 'http://127.0.0.1:8080',
).origin

test('streams a synthetic answer through the real Fake Chat app', async ({
  page,
}) => {
  const firstQuestion =
    'Synthetic manual question <b>not html</b> ' + 'x'.repeat(160)
  const secondQuestion = 'Synthetic follow-up question'

  const pageResponse = await page.goto('/')
  expect(pageResponse?.headers()['server']).toBe('nginx')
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

  await page.getByLabel('Message').fill(firstQuestion)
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
    firstQuestion,
  )
  await expect(
    page.getByTestId('assistant-message').last().locator('b'),
  ).toHaveCount(0)

  await page.getByLabel('Message').fill(secondQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message')).toHaveCount(2)
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'history=1',
  )
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'latest=Synthetic manual question',
  )

  await page.getByRole('button', { name: 'New chat' }).click()
  await expect(page.getByTestId('assistant-message')).toHaveCount(0)
  await expect(page.getByTestId('chat-status')).toHaveText('Ready')

  await page.getByLabel('Message').fill('Synthetic isolated question')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message')).toHaveCount(1)
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message')).not.toContainText(
    'history=',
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
  await page.getByLabel('Message').fill(successfulQuestion)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')

  const stoppedQuestion =
    'Synthetic response that should be stopped ' + 'x'.repeat(450)
  await page.getByLabel('Message').fill(stoppedQuestion)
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
  await page.getByLabel('Message').fill(continuationQuestion)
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
  const response = await page.request.post('/api/chat', {
    headers: {
      Origin: chatOrigin,
      'Content-Type': 'application/json',
    },
    data: {
      conversationId: randomUUID(),
      runId: randomUUID(),
      newConversation: true,
      message: 'x'.repeat(20 * 1024),
    },
  })

  expect(response.status()).toBe(413)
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
