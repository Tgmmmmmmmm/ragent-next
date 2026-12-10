import { expect, test } from '@playwright/test'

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

test('runs the approved WebClient path through Nginx against the local HTTP Stub', async ({
  page,
  request,
}) => {
  const adminUrl = process.env.STUB_ADMIN_URL
  expect(adminUrl).toBeTruthy()
  const resetResponse = await request.post(
    adminUrl!.replace('/__admin/state', '/__admin/reset'),
  )
  expect(resetResponse.ok()).toBe(true)

  const pageResponse = await page.goto('/')
  expect(pageResponse?.headers()['server']).toBe('nginx')
  await login(page)
  await newChat(page)
  await expect(page.locator('.sidebar .eyebrow')).toContainText('Stub')
  await expect(page.getByText(/Current mode:/)).toContainText('STUB')

  await page.evaluate(() => {
    let firstChunkStatus: string | null = null
    const inspect = () => {
      const answer = document.querySelector('[data-testid="assistant-message"]')
      const status = document.querySelector('[data-testid="chat-status"]')
      if (
        firstChunkStatus === null &&
        answer?.textContent?.includes('Stub response to:')
      ) {
        firstChunkStatus = status?.textContent ?? ''
        document.documentElement.dataset.firstChunkStatus = firstChunkStatus
      }
    }
    new MutationObserver(inspect).observe(document.body, {
      childList: true,
      characterData: true,
      subtree: true,
    })
    inspect()
  })

  await page.getByRole('textbox', { name: 'Message' }).fill('Synthetic Stub protocol')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('assistant-message')).toContainText(
    'Stub response to: Synthetic Stub protocol',
  )
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.locator('.message-usage')).toContainText('Usage:')
  expect(
    await page.evaluate(
      () => document.documentElement.dataset.firstChunkStatus,
    ),
  ).toBe('Streaming')

  const state = await request.get(adminUrl!)
  expect(state.ok()).toBe(true)
  expect(await state.json()).toMatchObject({ requests: 1, completed: 1 })

  await page.getByRole('textbox', { name: 'Message' }).fill('Synthetic Stub follow-up')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'history=1',
  )

  const stopped =
    'Synthetic Stub response that should stop ' + 'x'.repeat(450)
  await page.getByRole('textbox', { name: 'Message' }).fill(stopped)
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByRole('button', { name: 'Stop' })).toBeVisible()
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'Stub response to: Synthetic Stub response',
  )
  await page.getByRole('button', { name: 'Stop' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Cancelled', {
    timeout: 5_000,
  })

  await expect
    .poll(async () => {
      const current = await request.get(adminUrl!)
      return (await current.json()) as {
        requests: number
        active: number
        cancelled: number
      }
    })
    .toMatchObject({ requests: 3, active: 0 })

  await page.getByRole('textbox', { name: 'Message' }).fill('Synthetic Stub after cancel')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message').last()).toContainText(
    'history=2',
  )

  await page.getByRole('textbox', { name: 'Message' }).fill('Synthetic Stub over budget')
  await page.getByRole('button', { name: 'Send' }).click()
  await expect(page.getByTestId('chat-status')).toHaveText('Failed')
  await expect(page.locator('.error-message')).toContainText(
    'The Chat response failed',
  )

  const finalState = await request.get(adminUrl!)
  expect(finalState.ok()).toBe(true)
  const body = (await finalState.json()) as {
    requests: number
    active: number
    cancelled: number
  }
  expect(body.requests).toBe(4)
  expect(body.active).toBe(0)
  expect(body.cancelled).toBeGreaterThanOrEqual(1)
})
