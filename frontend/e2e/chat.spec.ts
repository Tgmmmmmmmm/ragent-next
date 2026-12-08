import { expect, test } from '@playwright/test'

test.beforeEach(async ({ context }) => {
  await context.route('**/*', (route) => {
    const url = new URL(route.request().url())
    if (url.origin === 'http://127.0.0.1:8080') {
      return route.continue()
    }
    return route.abort('blockedbyclient')
  })
})

test('streams a synthetic answer through the real Fake Chat app', async ({
  page,
}) => {
  const syntheticQuestion =
    'Synthetic manual question <b>not html</b> ' + 'x'.repeat(160)

  await page.goto('/')
  await page.getByLabel('Message').fill(syntheticQuestion)
  await page.getByRole('button', { name: 'Send' }).click()

  await expect(
    page.evaluate(() =>
      fetch('https://example.com').then(
        () => false,
        () => true,
      ),
    ),
  ).resolves.toBe(true)
  await expect(page.getByTestId('chat-status')).toHaveText('Streaming')
  await expect(page.getByTestId('assistant-message')).toContainText(
    'Fake response to:',
  )
  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message')).toContainText(
    syntheticQuestion,
  )
  await expect(page.getByTestId('assistant-message').locator('b')).toHaveCount(
    0,
  )
})

test('rejects a state-changing request without a nonce', async ({
  page,
}) => {
  const response = await page.request.post('/api/chat', {
    headers: {
      Origin: 'http://127.0.0.1:8080',
      'Content-Type': 'application/json',
    },
    data: { message: 'Synthetic negative case' },
  })

  expect(response.status()).toBe(403)
})

test('rejects a request body above the ingress limit', async ({ page }) => {
  const response = await page.request.post('/api/chat', {
    headers: {
      Origin: 'http://127.0.0.1:8080',
      'Content-Type': 'application/json',
    },
    data: { message: 'x'.repeat(20 * 1024) },
  })

  expect(response.status()).toBe(413)
})
