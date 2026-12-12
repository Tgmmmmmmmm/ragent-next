import { expect, test } from '@playwright/test'

async function login(page: import('@playwright/test').Page) {
  await page.getByLabel('Username').fill('e2e-user')
  await page.getByLabel('Password').fill('synthetic-e2e-password')
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.locator('button.new-chat-button')).toBeVisible()
}

test('manages a private knowledge base and plain-text source through Nginx', async ({
  page,
}) => {
  const baseName = `Synthetic manual ${Date.now()}`
  const source =
    'Synthetic manual\n\nFact: local knowledge is account-private.\n<img src=x onerror=alert(1)>'

  const pageResponse = await page.goto('/')
  expect(pageResponse?.headers()['server']).toBe('nginx')
  await login(page)
  await page.getByRole('button', { name: 'Knowledge' }).click()
  await expect(page.getByRole('heading', { name: 'Knowledge' })).toBeVisible()

  await page.getByLabel('New knowledge base').fill(baseName)
  await page.getByRole('button', { name: 'Create' }).click()
  await expect(page.getByRole('heading', { name: baseName })).toBeVisible()

  await page.getByLabel('Upload TXT or Markdown (max 64 KiB)').setInputFiles({
    name: 'manual.md',
    mimeType: 'text/markdown',
    buffer: Buffer.from(source, 'utf8'),
  })
  const row = page.getByTestId('knowledge-document')
  await expect(row).toHaveCount(1)
  await expect(row).toContainText('manual.md')
  await expect(row).toContainText('READY', { timeout: 10_000 })
  await expect(row).toContainText('v1')

  await page.getByLabel('Search this knowledge base').fill('account-private')
  await page.getByRole('button', { name: 'Search' }).click()
  await expect(page.getByLabel('Search results')).toContainText('manual.md')
  await expect(page.getByLabel('Search results')).toContainText('account-private')

  await page.getByRole('button', { name: 'View source' }).click()
  const sourcePanel = page.getByTestId('knowledge-source')
  await expect(sourcePanel).toContainText('Fact: local knowledge is account-private.')
  await expect(sourcePanel).toContainText('<img src=x onerror=alert(1)>')
  await expect(sourcePanel.locator('img')).toHaveCount(0)

  await page.reload()
  await page.getByRole('button', { name: 'Knowledge' }).click()
  await expect(
    page.locator('.knowledge-list button.conversation-item', { hasText: baseName }),
  ).toBeVisible()

  page.once('dialog', (dialog) => dialog.accept())
  await page.getByRole('button', { name: 'Delete document manual.md' }).click()
  await expect(page.getByTestId('knowledge-document')).toHaveCount(0)

  page.once('dialog', (dialog) => dialog.accept())
  await page
    .getByRole('button', { name: `Delete knowledge base ${baseName}` })
    .click()
  await expect(page.getByRole('heading', { name: baseName })).toHaveCount(0)
})
