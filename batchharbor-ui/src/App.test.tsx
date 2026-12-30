import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { STATES, type Dashboard, type Execution, type Update } from './api'
import { App } from './App'

const minutesAgo = (minutes: number) => new Date(Date.now() - minutes * 60_000).toISOString()

function run(id: number, jobName: string, change: Partial<Execution> = {}): Execution {
  return {
    id,
    instanceId: id,
    jobName,
    state: 'COMPLETED',
    startedAt: minutesAgo(60),
    endedAt: minutesAgo(59),
    durationMs: 60_000,
    node: { hostName: 'app-1', lastHeartbeatAt: minutesAgo(0) },
    ...change,
  }
}

let history: Execution[]
let answer: ((path: string) => Response) | null
/** Open streams of events. */
let streams: Set<ReadableStreamDefaultController<Uint8Array>>
let requests: string[]

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function update(): Update {
  return {
    now: new Date().toISOString(),
    stale: false,
    dashboard: {
      counts: Object.fromEntries(
        STATES.map((state) => [state, history.filter((it) => it.state === state).length]),
      ) as Dashboard['counts'],
      jobs: [...new Map([...history].reverse().map((it) => [it.jobName, it])).values()],
      recent: { items: history, nextCursor: null },
      stuck: history.filter((it) => it.state === 'STUCK'),
    },
  }
}

function send(stream: ReadableStreamDefaultController<Uint8Array>, message: Update) {
  const bytes = new TextEncoder().encode(`data:${JSON.stringify(message)}\n\n`)
  // A network cuts messages anywhere, even inside a letter.
  const middle = bytes.length >> 1
  stream.enqueue(bytes.slice(0, middle))
  stream.enqueue(bytes.slice(middle))
}

function push(message = update()) {
  streams.forEach((it) => send(it, message))
}

function breakStreams() {
  streams.forEach((it) => it.error(new TypeError('network error')))
  streams.clear()
}

const count = (path: string) => requests.filter((it) => it === 'api/' + path).length

function api(url: string): Response {
  const { pathname, searchParams } = new URL(url, 'http://x/')
  switch (pathname) {
    case '/api/session':
      return json({ user: 'anna', canAct: false, denial: null })
    case '/api/events':
      return new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            send(controller, update())
            streams.add(controller)
          },
        }),
        { headers: { 'Content-Type': 'text/event-stream' } },
      )
    case '/api/dashboard':
      return json(update())
    case '/api/audit':
      return json({ items: [], jobNames: {}, nextCursor: null })
    default: {
      const state = searchParams.get('state')
      const job = searchParams.get('job')
      const cursor = Number(searchParams.get('cursor') ?? Infinity)
      const size = Number(searchParams.get('size'))
      const found = history.filter((it) => (!state || it.state === state) && (!job || it.jobName === job) && it.id < cursor)
      return json({ items: found.slice(0, size), nextCursor: found.length > size ? found[size - 1]!.id : null })
    }
  }
}

beforeEach(() => {
  // jsdom has no layout, so it cannot scroll.
  Element.prototype.scrollIntoView = vi.fn()
  location.hash = ''
  answer = null
  requests = []
  streams = new Set()
  history = [
    run(3, 'settleOrders', {
      state: 'STUCK',
      endedAt: null,
      node: { hostName: 'app-2', lastHeartbeatAt: minutesAgo(30) },
    }),
    run(2, 'importPayments', { state: 'FAILED' }),
    run(1, 'cleanup'),
  ]
  vi.stubGlobal('fetch', async (url: string, { signal }: RequestInit) => {
    requests.push(url)
    const before = new Set(streams)
    const response = answer ? answer(url) : api(url)
    const opened = [...streams].find((it) => !before.has(it))
    signal?.addEventListener('abort', () => {
      if (opened && streams.delete(opened)) {
        opened.error(new DOMException('Aborted', 'AbortError'))
      }
    })
    return response
  })
})

afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

it('puts broken jobs first and says since when the node is silent', async () => {
  render(<App />)
  const attention = await screen.findByRole('table', { name: 'Needs attention' })
  expect(within(attention).getAllByRole('rowheader').map((it) => it.textContent)).toEqual(['settleOrders', 'importPayments'])
  expect(attention.textContent).toMatch(/app-2 silent since (?:\d{1,2} [A-Z][a-z]{2}, )?\d\d:\d\d/)
  expect(await screen.findByText('Live')).toBeTruthy()
  expect(screen.getByText('anna')).toBeTruthy()
  expect(document.title).toBe('(1 stuck) BatchHarbor')
})

it('says which time zone the times are in', () => {
  render(<App />)
  expect(screen.getByRole('contentinfo').textContent).toMatch(/^Times are in your time zone, [A-Z]+/)
})

it('moves the focus to a new page, so that a screen reader names it', async () => {
  const user = userEvent.setup()
  render(<App />)
  expect(document.activeElement).toBe(document.body)
  await user.click(screen.getByRole('link', { name: 'Action log' }))
  await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('main', { name: 'Action log' })))
})

it('filters by state and job and keeps the filters in the address', async () => {
  const user = userEvent.setup()
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Failed 1' }))
  await waitFor(() => expect(location.hash).toBe('#/?state=FAILED'))
  const table = await screen.findByRole('table', { name: 'Executions' })
  await waitFor(() => expect(within(table).getAllByRole('rowheader').map((it) => it.textContent)).toEqual(['importPayments']))
  expect(screen.queryByRole('table', { name: 'Needs attention' })).toBeNull()

  await user.selectOptions(screen.getByLabelText('Job'), 'cleanup')
  expect(await screen.findByText('Nothing matches these filters')).toBeTruthy()
  await user.click(screen.getByRole('button', { name: 'Stuck 1' }))
  const period = screen.getByLabelText<HTMLSelectElement>('Started')
  expect([period.disabled, period.value], 'stuck jobs are listed whatever their age').toEqual([true, 'all'])
  await user.click(await screen.findByRole('link', { name: 'Clear filters' }))
  expect(await screen.findByRole('table', { name: 'Needs attention' })).toBeTruthy()
})

it('goes to earlier executions and back', async () => {
  history = Array.from({ length: 60 }, (_, i) => run(60 - i, 'cleanup'))
  const user = userEvent.setup()
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Show earlier' }))
  const table = await screen.findByRole('table', { name: 'Earlier executions' })
  expect(within(table).getAllByRole('rowheader')).toHaveLength(10)
  expect(document.activeElement).toBe(table)
  await user.click(screen.getByRole('button', { name: 'Back to newest' }))
  const newest = await screen.findByRole('table', { name: 'Executions' })
  expect(within(newest).getAllByRole('rowheader')).toHaveLength(50)
  expect(document.activeElement).toBe(newest)
  expect(vi.mocked(newest.scrollIntoView).mock.contexts, 'both start at the top').toEqual([table, newest])
})

it('leaves the focus on a filter if the page before it did not load', async () => {
  history = Array.from({ length: 60 }, (_, i) => run(60 - i, 'cleanup'))
  const user = userEvent.setup()
  render(<App />)
  answer = (path) => (path.startsWith('api/executions') ? json({ detail: 'The database is down' }, 503) : api(path))
  await user.click(await screen.findByRole('button', { name: 'Show earlier' }))
  await screen.findByRole('alert')
  answer = null
  const job = screen.getByLabelText('Job')
  await user.selectOptions(job, 'cleanup')
  await screen.findByRole('table', { name: 'Executions' })
  expect(document.activeElement).toBe(job)
})

it('shows a change at once and asks for nothing', async () => {
  render(<App />)
  await screen.findByText('Live')
  const before = requests.length
  history = [run(4, 'buildReports', { state: 'RUNNING', endedAt: null, durationMs: 0 }), ...history]
  push()
  expect(await screen.findByRole('rowheader', { name: 'buildReports' })).toBeTruthy()
  expect(requests).toHaveLength(before)
})

it('counts the time of a running job by itself', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  history = [run(4, 'buildReports', { state: 'RUNNING', startedAt: minutesAgo(1), endedAt: null, durationMs: 0 })]
  render(<App />)
  const table = await screen.findByRole('table', { name: 'Executions' })
  expect(table.textContent).not.toContain('1 min 2')
  await vi.advanceTimersByTimeAsync(20_000)
  expect(table.textContent).toMatch(/1 min 2[0-3] s/)
})

it('loads a filtered list again after a change', async () => {
  location.hash = '#/?state=FAILED'
  render(<App />)
  await screen.findByRole('rowheader', { name: 'importPayments' })
  history = [run(4, 'buildReports', { state: 'FAILED' }), ...history]
  push()
  expect(await screen.findByRole('rowheader', { name: 'buildReports' })).toBeTruthy()
})

it('connects again, and keeps the last data when the server is gone', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  render(<App />)
  await screen.findByText('Live')
  answer = () => {
    throw new TypeError('Failed to fetch')
  }
  breakStreams()
  await vi.advanceTimersByTimeAsync(2000)
  expect((await screen.findByRole('alert')).textContent).toContain('No new data, trying again')
  expect(screen.getAllByRole('rowheader', { name: 'cleanup' })).toHaveLength(1)

  answer = null
  history = [run(4, 'buildReports'), ...history]
  await vi.advanceTimersByTimeAsync(6000)
  expect(await screen.findByText('Live')).toBeTruthy()
  expect(screen.getByRole('rowheader', { name: 'buildReports' })).toBeTruthy()
})

it('asks a server that is gone less and less often, and a new one as usual', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  answer = () => {
    throw new TypeError('Failed to fetch')
  }
  render(<App />)
  await screen.findByRole('alert')
  await vi.advanceTimersByTimeAsync(5 * 60_000)
  // After 5, 10, 20, 40 and then 60 seconds, a quarter more or less.
  for (const path of ['events', 'dashboard', 'session']) {
    expect(count(path), path).toBeGreaterThan(6)
    expect(count(path), path).toBeLessThan(12)
  }

  answer = (path) => (path.endsWith('events') ? json({}, 503) : api(path))
  await vi.advanceTimersByTimeAsync(75_000)
  expect(await screen.findByText('Live')).toBeTruthy()
  const before = count('dashboard')
  await vi.advanceTimersByTimeAsync(60_000)
  expect(count('dashboard') - before).toBeGreaterThan(9)
})

it('asks often again when the user comes back to the tab', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  answer = () => {
    throw new TypeError('Failed to fetch')
  }
  render(<App />)
  await screen.findByRole('alert')
  await vi.advanceTimersByTimeAsync(5 * 60_000)
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
  document.dispatchEvent(new Event('visibilitychange'))
  requests = []
  await vi.advanceTimersByTimeAsync(60_000)
  expect(requests).toEqual([])
  hidden.mockReturnValue(false)
  document.dispatchEvent(new Event('visibilitychange'))
  await vi.advanceTimersByTimeAsync(20_000)
  // At once, then after 5 and 10 seconds, a quarter more or less.
  expect([count('session'), count('dashboard')]).toEqual([3, 3])
  hidden.mockRestore()
})

it('says when the server cannot read the database', async () => {
  render(<App />)
  await screen.findByText('Live')
  push({ now: new Date().toISOString(), stale: true, dashboard: null })
  expect((await screen.findByRole('alert')).textContent).toContain('The server cannot read the database, see the application log')
  expect(screen.getByRole('rowheader', { name: 'cleanup' })).toBeTruthy()
  push()
  expect(await screen.findByText('Live')).toBeTruthy()
})

it('uses ordinary requests when a proxy holds the stream back', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  answer = (path) =>
    path.endsWith('events')
      ? new Response(new ReadableStream({ start: (it) => void streams.add(it) }), {
          headers: { 'Content-Type': 'text/event-stream' },
        })
      : api(path)
  render(<App />)
  await vi.advanceTimersByTimeAsync(5500)
  expect(await screen.findByText('Live')).toBeTruthy()
  expect(streams.size, 'the silent stream is closed').toBe(0)
  history = [run(4, 'buildReports'), ...history]
  await vi.advanceTimersByTimeAsync(11_000)
  expect(screen.getByRole('rowheader', { name: 'buildReports' })).toBeTruthy()
})

it('opens a new stream when the old one falls silent', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  render(<App />)
  await screen.findByText('Live')
  await vi.advanceTimersByTimeAsync(25_000)
  expect(count('events')).toBe(1)
  await vi.advanceTimersByTimeAsync(8000)
  expect([count('events'), streams.size]).toEqual([2, 1])
})

it('lets go of the connection while the tab is hidden', async () => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  render(<App />)
  await screen.findByText('Live')
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true)
  document.dispatchEvent(new Event('visibilitychange'))
  await waitFor(() => expect(streams.size).toBe(0))
  const before = requests.length
  await vi.advanceTimersByTimeAsync(120_000)
  expect(requests).toHaveLength(before)
  hidden.mockReturnValue(false)
  document.dispatchEvent(new Event('visibilitychange'))
  await waitFor(() => expect(streams.size).toBe(1))
  hidden.mockRestore()
})

it('offers to sign in when the session has ended', async () => {
  answer = () => json({}, 401)
  render(<App />)
  expect((await screen.findByRole('alert')).textContent).toContain('You are signed out')
  expect(screen.getByRole('button', { name: 'Sign in' })).toBeTruthy()
})

it('says which role is missing and does not offer to sign in again', async () => {
  answer = (path) => (path.endsWith('session') ? api(path) : json({ detail: 'BatchHarbor requires the role VIEWER' }, 403))
  render(<App />)
  expect((await screen.findByRole('alert')).textContent).toContain('BatchHarbor requires the role VIEWER')
  expect(screen.queryByRole('button', { name: 'Sign in' })).toBeNull()
  expect(screen.queryByRole('table')).toBeNull()
})

it.each([401, 403])('stops asking after %i until the user comes back to the tab', async (status) => {
  vi.useFakeTimers({ shouldAdvanceTime: true })
  answer = () => json({}, status)
  render(<App />)
  await screen.findByRole('alert')
  await vi.advanceTimersByTimeAsync(1000)
  const before = requests.length
  await vi.advanceTimersByTimeAsync(120_000)
  expect(requests).toHaveLength(before)

  answer = null
  document.dispatchEvent(new Event('visibilitychange'))
  expect(await screen.findByText('Live')).toBeTruthy()
  expect(streams.size).toBe(1)
})

it('explains an empty history', async () => {
  history = []
  render(<App />)
  expect(await screen.findByText('No job has run yet')).toBeTruthy()
  expect(screen.getByText('spring-boot-starter-batch-jdbc')).toBeTruthy()
})

it('shows a job name as text, never as HTML', async () => {
  history = [run(1, '<img src=x onerror=alert(1)>')]
  render(<App />)
  expect(await screen.findByRole('rowheader', { name: '<img src=x onerror=alert(1)>' })).toBeTruthy()
  expect(document.querySelector('img')).toBeNull()
})
