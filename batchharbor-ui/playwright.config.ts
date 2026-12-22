import { defineConfig } from '@playwright/test'

/**
 * Tests of the running demo in a real browser. They change its data, so start a new one:
 *
 *   docker compose down && docker compose up --build -d
 *   npm run e2e
 *
 * Uses the installed Google Chrome. Another browser: BROWSER_CHANNEL=msedge
 */
export default defineConfig({
  testDir: 'e2e',
  outputDir: 'target/e2e',
  // One demo for everybody.
  workers: 1,
  fullyParallel: false,
  forbidOnly: !!process.env.CI,
  // settleOrders is considered stuck after a minute of silence.
  timeout: 150_000,
  expect: { timeout: 15_000 },
  reporter: [['list'], ['html', { outputFolder: 'target/e2e-report', open: 'never' }]],
  use: {
    baseURL: process.env.BATCHHARBOR_URL ?? 'http://localhost:8080',
    channel: process.env.BROWSER_CHANNEL ?? 'chrome',
    trace: 'retain-on-failure',
  },
})
