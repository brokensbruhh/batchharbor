import { test as base, expect, type Page } from '@playwright/test'

/** Fails the test if the browser complains, for example about the Content-Security-Policy. */
export const test = base.extend<{ quietBrowser: void }>({
  quietBrowser: [
    async ({ page }, use) => {
      const complaints: string[] = []
      page.on('console', (message) => {
        const { url } = message.location()
        // The demo page and the login page of Spring Security have no icon, and that is fine.
        if ((message.type() === 'error' || message.type() === 'warning') && !url.endsWith('/favicon.ico')) {
          complaints.push(`${message.text()} ${url}`)
        }
      })
      page.on('pageerror', (error) => complaints.push(error.message))
      await use()
      expect(complaints).toEqual([])
    },
    { auto: true },
  ],
})

export { expect }

/** Demo passwords equal the names. */
export async function signIn(page: Page, user: 'operator' | 'viewer') {
  await page.goto('/login')
  await page.getByPlaceholder('Username').fill(user)
  await page.getByPlaceholder('Password').fill(user)
  await page.getByRole('button', { name: 'Sign in' }).click()
  await expect(page.getByRole('heading', { name: 'BatchHarbor demo' })).toBeVisible()
}

/** Opens the newest run of the job in the given state, waiting until it appears. */
export async function openRun(page: Page, state: string, job: string, timeout?: number) {
  await page.goto('/batchharbor/')
  // The last run of the demo history. Before it, a failed run may be the one that the demo abandons a moment later.
  const lastOfHistory = page.getByRole('row').filter({ hasText: 'Stopped' }).getByRole('link', { name: 'buildReports' })
  await expect(lastOfHistory.first()).toBeVisible({ timeout: 60_000 })
  await page
    .getByRole('row')
    .filter({ hasText: state })
    .getByRole('link', { name: job })
    .first()
    .click({ timeout })
  await expect(title(page)).toContainText(job)
}

export function title(page: Page) {
  return page.locator('.run-head h2').first()
}

export function runState(page: Page) {
  return page.locator('.run-head p').first()
}

export function step(page: Page, name: string) {
  return page.getByRole('table', { name: 'Steps' }).getByRole('row').filter({ hasText: name })
}
