import { expect, openRun, runState, signIn, step, test, title } from './console.ts'

test('a viewer sees everything but changes nothing', async ({ page }) => {
  await signIn(page, 'viewer')
  await expect(page.getByRole('button', { name: 'Repair the payment file' })).toHaveCount(0)
  await page.goto('/batchharbor/')
  // The link does not cover the row, so its text can be selected and the time shows the full date.
  await page.getByRole('row').filter({ hasText: 'buildReports' }).first().locator('time').hover()
  await openRun(page, 'Failed', 'importPayments', 60_000)

  await expect(page.getByRole('heading', { name: 'Error in savePayments' })).toBeVisible()
  await expect(page.getByText('Actions require the role BATCHHARBOR_OPERATOR')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Restart' })).toHaveCount(0)
})

test('a failed job goes on from the place where it failed', async ({ page }) => {
  await signIn(page, 'operator')
  await openRun(page, 'Failed', 'importPayments', 60_000)
  const failedRun = page.url()
  await expect(page.getByText('Payment 31200 in')).toBeVisible()
  await expect(step(page, 'savePayments')).toContainText('31,100')

  await page.goto('/')
  await page.getByRole('button', { name: 'Repair the payment file' }).click()
  await expect(page.getByText('The payment file is repaired.')).toBeVisible()

  await page.goto(failedRun)
  await page.getByRole('button', { name: 'Restart' }).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByLabel('Reason for the action log, optional').fill('IBAN added')
  await dialog.getByRole('button', { name: 'Restart' }).click()

  await expect(runState(page)).toContainText('Attempt 2 of 2')
  await expect(runState(page)).toContainText('Completed')
  await expect(step(page, 'checkFile')).toContainText('Not repeated')
  await expect(step(page, 'savePayments')).toContainText('8,900')

  await page.getByRole('link', { name: 'Action log' }).click()
  const entry = page.getByRole('row').filter({ hasText: 'IBAN added' })
  await expect(entry).toContainText('Started run')
  await expect(entry).toContainText('operator')
})

test('a running job stops and can be abandoned', async ({ page }) => {
  await signIn(page, 'operator')
  await openRun(page, 'Running', 'buildReports', 60_000)

  await page.getByRole('button', { name: 'Stop' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Stop' }).click()
  await expect(runState(page)).toContainText('Stopped')

  const menu = page.getByText('More actions')
  await menu.click()
  await page.getByRole('button', { name: 'Abandon' }).click()
  await page.keyboard.press('Escape')
  await expect(menu).toBeFocused()

  await menu.click()
  await page.getByRole('button', { name: 'Abandon' }).click()
  const dialog = page.getByRole('dialog')
  const abandon = dialog.getByRole('button', { name: 'Abandon' })
  await expect(abandon).toBeDisabled()
  await dialog.getByLabel('to confirm').fill('buildReports')
  await abandon.click()
  await expect(runState(page)).toContainText('Abandoned')
})

test('a job of a dead node is recovered and restarted', async ({ page }) => {
  await signIn(page, 'operator')
  await openRun(page, 'Stuck', 'settleOrders', 120_000)
  await expect(page.getByRole('heading', { name: 'The node is gone' })).toBeVisible()

  await page.getByRole('button', { name: 'Recover' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Recover' }).click()
  await expect(runState(page)).toContainText('Failed')

  await page.getByRole('button', { name: 'Restart' }).click()
  await page.getByRole('dialog').getByRole('button', { name: 'Restart' }).click()
  await expect(runState(page)).toContainText('Attempt 2 of 2')
  await expect(runState(page)).toContainText('Completed')
  await expect(step(page, 'settle')).toContainText('40')
})

test('the console fits a phone', async ({ page }) => {
  await page.setViewportSize({ width: 375, height: 812 })
  await signIn(page, 'operator')
  await openRun(page, 'Failed', 'syncCatalog', 60_000)
  await expect(page.getByRole('heading', { name: 'Error in syncSupplier:supplier-5' })).toBeVisible()
  await page.getByText('More actions').click()
  const menu = (await page.locator('.menu ul').boundingBox())!
  expect(menu.x + menu.width).toBeLessThanOrEqual(375)

  for (const path of [new URL(page.url()).hash, '#/log', '#/']) {
    await page.goto('/batchharbor/' + path)
    // The log may still be empty.
    await expect(page.locator('main').locator('tbody tr, h2').first()).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth), path).toBeLessThanOrEqual(375)
  }
  await expect(title(page)).toHaveCount(0)

  await page.getByRole('row').filter({ hasText: 'syncCatalog' }).first().click({ position: { x: 330, y: 40 } })
  await expect(title(page), 'the whole row opens the run').toContainText('syncCatalog')
})
