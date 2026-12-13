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
  await page.getByRole('button', { name: 'Knowledge', exact: true }).click()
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
  await page.getByRole('button', { name: 'Knowledge', exact: true }).click()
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

test('grounds a RAG answer with a persisted source citation', async ({
  page,
}) => {
  test.setTimeout(60_000)
  const baseName = `Synthetic RAG library ${Date.now()}`
  const source =
    'Synthetic support handbook\n\nFact: the support desk opens at nine.\nOnly synthetic data is used.'

  await page.goto('/')
  await login(page)
  await page.getByRole('button', { name: 'Knowledge', exact: true }).click()
  await page.getByLabel('New knowledge base').fill(baseName)
  await page.getByRole('button', { name: 'Create' }).click()
  await expect(page.getByRole('heading', { name: baseName })).toBeVisible()
  await page.getByLabel('Upload TXT or Markdown (max 64 KiB)').setInputFiles({
    name: 'support.md',
    mimeType: 'text/markdown',
    buffer: Buffer.from(source, 'utf8'),
  })
  const documentRow = page.getByTestId('knowledge-document')
  await expect(documentRow).toContainText('READY', { timeout: 10_000 })

  await page.getByRole('button', { name: 'Chat', exact: true }).click()
  await page.getByLabel('New conversation type').selectOption('RAG')
  await page.getByLabel('Knowledge base').selectOption({ label: baseName })
  await page.getByRole('button', { name: 'New chat', exact: true }).click()
  await page
    .getByRole('textbox', { name: 'Message' })
    .fill('When does the synthetic support desk open?')
  await page.getByRole('button', { name: 'Send' }).click()

  await expect(page.getByTestId('chat-status')).toHaveText('Complete')
  await expect(page.getByTestId('assistant-message')).toContainText(
    'Synthetic grounded answer [1]',
  )
  const citations = page.getByLabel('Answer sources')
  await expect(citations).toContainText('[1] support.md')

  await page.getByRole('button', { name: 'Knowledge', exact: true }).click()
  page.once('dialog', (dialog) => dialog.accept())
  await page.getByRole('button', { name: 'Delete document support.md' }).click()
  await expect(page.getByTestId('knowledge-document')).toHaveCount(0)

  await page.reload()
  await expect(page.getByTestId('chat-status')).toHaveText('Ready')
  await expect(page.getByLabel('Answer sources')).toContainText('source deleted')

  await page.getByRole('button', { name: 'Knowledge', exact: true }).click()
  page.once('dialog', (dialog) => dialog.accept())
  await page
    .getByRole('button', { name: `Delete knowledge base ${baseName}` })
    .click()
  await expect(page.getByRole('heading', { name: baseName })).toHaveCount(0)
})
