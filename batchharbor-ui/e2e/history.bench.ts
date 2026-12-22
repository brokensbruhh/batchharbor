import { expect, signIn, test } from './console.ts'

const RUNS = 15

/** Measures the console on a large history, see batchharbor-demo/bench/README.md. */
test('time to open', async ({ page }) => {
  await signIn(page, 'viewer')
  await page.goto('/batchharbor/')
  await expect(page.getByRole('row').nth(1)).toBeVisible()
  const newest = await page.evaluate(async () => (await (await fetch('api/executions?size=1')).json()).items[0].id as number)

  const requests = {
    'API first page': 'api/executions',
    'API summary': 'api/overview',
    'API job list': 'api/jobs',
    'API failed only': 'api/executions?state=FAILED',
    'API stuck only': 'api/executions?state=STUCK',
    'API one job': 'api/executions?job=job7',
    'API old page': `api/executions?cursor=${newest - 90_000}`,
    'API one run': `api/executions/${newest - 50_000}`,
  }
  // A misspelt parameter is ignored by the server and would make the numbers meaningless.
  const rows = (url: string) => page.evaluate(async (it) => (await (await fetch(it)).json()).items as { id: number; jobName: string; state: string }[], url)
  expect(new Set((await rows(requests['API one job'])).map((it) => it.jobName))).toEqual(new Set(['job7']))
  expect(new Set((await rows(requests['API failed only'])).map((it) => it.state))).toEqual(new Set(['FAILED']))
  expect((await rows(requests['API stuck only'])).length).toBe(1)
  expect((await rows(requests['API old page']))[0]!.id).toBeLessThan(newest - 90_000)

  for (const [name, url] of Object.entries(requests)) {
    const times: number[] = []
    for (let i = 0; i < RUNS; i++) {
      times.push(
        await page.evaluate(async (it) => {
          const start = performance.now()
          const response = await fetch(it)
          await response.text()
          if (!response.ok) {
            throw new Error(`${it}: ${response.status}`)
          }
          return performance.now() - start
        }, url),
      )
    }
    report(name, times)
  }

  for (const [name, hash] of Object.entries({ 'Screen: list': '#/', 'Screen: run': `#/run/${newest - 50_000}` })) {
    const times: number[] = []
    for (let i = 0; i < RUNS; i++) {
      // A new document every time: a change of the hash alone would not load the page again.
      await page.goto('about:blank')
      await page.goto('/batchharbor/' + hash, { waitUntil: 'commit' })
      times.push(
        await page.evaluate(
          () =>
            new Promise<number>((resolve) => {
              const check = () => (document.querySelector('tbody tr') ? resolve(performance.now()) : requestAnimationFrame(check))
              check()
            }),
        ),
      )
    }
    report(name, times)
  }
})

function report(name: string, times: number[]) {
  times.sort((a, b) => a - b)
  console.log(`BENCH ${name.padEnd(18)} median ${times[RUNS >> 1]!.toFixed(0)} ms, worst ${times[RUNS - 1]!.toFixed(0)} ms`)
}
