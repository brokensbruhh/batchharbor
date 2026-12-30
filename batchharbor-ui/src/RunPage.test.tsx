import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { STATES, type Action, type ActionDecision, type Dashboard, type Details, type Execution, type Step, type Update } from './api'
import { App } from './App'
import { usePolling } from './usePolling'

const START = '2026-12-22T10:00:00Z'

function execution(id: number, change: Partial<Execution> = {}): Execution {
  return {
    id,
    instanceId: 1,
    jobName: 'importPayments',
    state: 'FAILED',
    startedAt: START,
    endedAt: '2026-12-22T10:01:00Z',
    durationMs: 60_000,
    node: { hostName: 'app-1', lastHeartbeatAt: START },
    ...change,
  }
}

function step(name: string, change: Partial<Step> = {}): Step {
  return {
    id: 1,
    name,
    status: 'COMPLETED',
    startedAt: START,
    endedAt: '2026-12-22T10:00:41Z',
    durationMs: 41_000,
    read: 0,
    written: 0,
    filtered: 0,
    skipped: 0,
    commits: 1,
    rollbacks: 0,
    exitMessage: null,
    ...change,
  }
}

const allow = (type: ActionDecision['type'], warning: string | null = null) => ({ type, allowed: true, reason: null, warning, note: null })
const deny = (type: ActionDecision['type'], reason: string) => ({ type, allowed: false, reason, warning: null, note: null })

function action(change: Partial<Action> = {}): Action {
  return {
    key: 'k',
    executionId: 6,
    type: 'RESTART',
    status: 'SUCCEEDED',
    user: 'operator',
    reason: null,
    warning: null,
    message: null,
    newExecutionId: 9,
    requestedAt: START,
    finishedAt: START,
    ...change,
  }
}

interface Sent {
  path: string
  key: string
  csrf: string
  body: unknown
}

let runs: Record<number, Details>
let log: Action[]
let denial: string | null
let sent: Sent[]
let answers: (() => Response)[]
let session: (() => Response) | null
let poll: (() => Response) | null
let requests: string[]
let stream: ReadableStreamDefaultController<Uint8Array> | null
let sseEnabled: boolean
let initialDashboard: Dashboard | null

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
}

function dashboardOf(items: Execution[]): Dashboard {
  return {
    counts: Object.fromEntries(STATES.map((state) => [state, items.filter((it) => it.state === state).length])) as Dashboard['counts'],
    jobs: [...new Map([...items].reverse().map((it) => [it.jobName, it])).values()],
    recent: { items, nextCursor: null },
    stuck: items.filter((it) => it.state === 'STUCK'),
  }
}

function pushDashboard(dashboard: Dashboard) {
  const message: Update = { now: new Date().toISOString(), stale: false, dashboard }
  stream!.enqueue(new TextEncoder().encode(`data:${JSON.stringify(message)}\n\n`))
}

function failedImport(change: Partial<Details> = {}): Details {
  return {
    execution: execution(6),
    exitCode: 'FAILED',
    failureCause: 'IllegalStateException: Payment 31200 has no IBAN',
    exitMessage: 'FatalStepExecutionException\n\tat A.java',
    parameters: [
      { name: 'batch', type: 'java.lang.String', value: 'payments', identifying: true, masked: false },
      { name: 'apiToken', type: 'java.lang.String', value: '******', identifying: false, masked: true },
    ],
    steps: [
      step('checkFile'),
      step('savePayments', { status: 'FAILED', read: 31_200, written: 31_100, rollbacks: 1, exitMessage: 'Trace of the step\n\tat B.java' }),
    ],
    doneEarlier: [],
    attempts: [execution(6)],
    attempt: 1,
    attemptCount: 1,
    allowedActions: [
      deny('STOP', 'It is not running'),
      allow('RESTART'),
      allow('ABANDON', 'The job will never run again with the same parameters.'),
      deny('RECOVER', 'It is not running'),
    ],
    ...change,
  }
}

beforeEach(() => {
  // jsdom knows the element, but not how to open it.
  HTMLDialogElement.prototype.showModal = function () {
    this.open = true
  }
  HTMLDialogElement.prototype.close = function () {
    this.open = false
    this.dispatchEvent(new Event('close'))
  }
  location.hash = '#/run/6'
  denial = null
  session = null
  poll = null
  sent = []
  answers = []
  log = []
  requests = []
  stream = null
  sseEnabled = false
  initialDashboard = null
  const second = execution(9, { state: 'COMPLETED' })
  runs = {
    6: failedImport(),
    9: failedImport({
      execution: second,
      failureCause: null,
      exitMessage: null,
      steps: [step('savePayments', { read: 8900, written: 8900 })],
      doneEarlier: [{ name: 'checkFile', executionId: 6 }],
      attempts: [second, execution(6)],
      attempt: 2,
      attemptCount: 2,
      allowedActions: [deny('STOP', 'It is not running'), deny('RESTART', 'It is completed')],
    }),
  }
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    const { pathname, search, searchParams } = new URL(url, 'http://x/')
    if (init.method !== 'POST') {
      requests.push(pathname + search)
    }
    if (init.method === 'POST') {
      const headers = new Headers(init.headers)
      sent.push({
        path: pathname,
        key: headers.get('Idempotency-Key')!,
        csrf: headers.get('X-CSRF-TOKEN')!,
        body: JSON.parse(init.body as string),
      })
      return answers.shift()!()
    }
    if (pathname === '/api/events' && sseEnabled) {
      return new Response(
        new ReadableStream<Uint8Array>({
          start(controller) {
            stream = controller
            if (initialDashboard) {
              pushDashboard(initialDashboard)
            }
          },
        }),
        { headers: { 'Content-Type': 'text/event-stream' } },
      )
    }
    if (pathname === '/api/session') {
      if (session) return session()
      return json({ user: 'operator', canAct: !denial, denial, csrf: { headerName: 'X-CSRF-TOKEN', token: 'token-1' } })
    }
    if (pathname === '/api/audit') {
      const id = searchParams.get('execution')
      return json({ items: log.filter((it) => !id || it.executionId === Number(id)), jobNames: { 6: 'importPayments' }, nextCursor: null })
    }
    if (pathname.startsWith('/api/actions/')) {
      return poll ? poll() : json(log[0])
    }
    const run = runs[Number(pathname.split('/').pop())]
    if (pathname.startsWith('/api/executions/')) {
      return run ? json(run) : json({ detail: 'Job execution 77 does not exist' }, 404)
    }
    return json({ detail: 'No stream in this test' }, 503)
  })
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

const cells = (row: HTMLElement) => [...row.querySelectorAll('td')].map((it) => it.textContent)

it('tells what broke, where and why', async () => {
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'importPayments #6' })).toBeTruthy()
  expect(screen.getByRole('heading', { name: 'Error in savePayments' })).toBeTruthy()
  expect(screen.getByText('IllegalStateException: Payment 31200 has no IBAN')).toBeTruthy()
  expect(screen.getByText(/Trace of the step/).tagName).toBe('PRE')
  const row = within(screen.getByRole('table', { name: 'Steps' })).getByRole('rowheader', { name: 'savePayments' }).closest('tr')!
  expect(cells(row)).toEqual(['Failed', '', '41 s', '31,200', '31,1001 rollback'])
  expect(screen.getByText('payments')).toBeTruthy()
  expect(screen.getByText('hidden by BatchHarbor')).toBeTruthy()
  expect(screen.queryByRole('table', { name: 'Attempts' })).toBeNull()
})

it('says 0 ms for a very short step and nothing if the time is unknown', async () => {
  runs[6] = failedImport({
    steps: [
      step('checkFile', { endedAt: START, durationMs: 0 }),
      step('lost', { status: 'STARTED', endedAt: null, durationMs: null }),
      // The node died at once, and then somebody pressed Recover.
      step('recovered', { status: 'FAILED', endedAt: START, durationMs: null }),
      step('part:a', { status: 'FAILED', endedAt: START, durationMs: null }),
      step('part:b', { status: 'FAILED', endedAt: START, durationMs: null }),
    ],
  })
  render(<App />)
  const table = await screen.findByRole('table', { name: 'Steps' })
  const took = within(table).getAllByRole('row').slice(1).map((it) => cells(it)[2])
  expect(took).toEqual(['0 ms', '', '', ''])
})

it('restarts and opens the new attempt', async () => {
  const user = userEvent.setup()
  answers = [() => json(action())]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  const dialog = screen.getByRole('dialog', { name: 'Restart importPayments #6?' })
  await user.type(within(dialog).getByLabelText(/Reason/), 'file is repaired')
  await user.click(within(dialog).getByRole('button', { name: 'Restart' }))

  expect(await screen.findByRole('heading', { name: 'importPayments #9' })).toBeTruthy()
  expect(location.hash).toBe('#/run/9')
  expect(sent).toHaveLength(1)
  expect(sent[0]).toMatchObject({
    path: '/api/executions/6/actions',
    csrf: 'token-1',
    body: { type: 'RESTART', reason: 'file is repaired', confirmation: null },
  })
  expect(sent[0]!.key).toMatch(/^[0-9a-f]{32}$/)
  expect(screen.getByText('Attempt 2 of 2')).toBeTruthy()
  const done = screen.getByRole('rowheader', { name: 'checkFile' }).closest('tr')!
  expect(done.textContent).toContain('Not repeated, done in run 6')
  const attempts = within(screen.getByRole('table', { name: 'Attempts' }))
  expect(attempts.getAllByRole('link').map((it) => it.getAttribute('href'))).toEqual(['#/run/6'])
})

it('says that only the last attempts are in the list', async () => {
  runs[6] = failedImport({ attempts: [execution(9), execution(8)], attempt: 3, attemptCount: 5 })
  render(<App />)
  expect(await screen.findByText('Attempt 3 of 5')).toBeTruthy()
  expect(screen.getByRole('table', { name: 'Attempts, last 2 of 5' })).toBeTruthy()
})

it('waits for an action that takes long', async () => {
  const user = userEvent.setup()
  answers = [() => json(action({ status: 'IN_PROGRESS', newExecutionId: null }), 202)]
  log = [action()]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Restart' }))
  expect(await screen.findByRole('heading', { name: 'importPayments #9' }, { timeout: 3000 })).toBeTruthy()
})

it('stops waiting for an action when the dialog is closed', async () => {
  const user = userEvent.setup()
  answers = [() => json(action({ status: 'IN_PROGRESS', newExecutionId: null }), 202)]
  log = [action()]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  const dialog = within(screen.getByRole('dialog'))
  await user.click(dialog.getByRole('button', { name: 'Restart' }))
  await waitFor(() => expect(sent).toHaveLength(1))
  await user.click(dialog.getByRole('button', { name: 'Close' }))
  await act(() => new Promise((resolve) => setTimeout(resolve, 1200)))
  expect(requests.filter((it) => it.startsWith('/api/actions/'))).toEqual([])
  expect(location.hash).toBe('#/run/6')
})

it('names the steps that start again, and there is nothing to type', async () => {
  const user = userEvent.setup()
  const note = 'These steps have no saved position and will repeat all their work, including what is already done: savePayments.'
  runs[6] = failedImport({ allowedActions: [{ ...allow('RESTART'), note }] })
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  const dialog = within(screen.getByRole('dialog'))
  expect(dialog.getByText(note)).toBeTruthy()
  expect(dialog.queryByLabelText(/to confirm/)).toBeNull()
  expect(dialog.getByRole<HTMLButtonElement>('button', { name: 'Restart' }).disabled).toBe(false)
})

it('hides Abandon in the menu and asks for the name of the job', async () => {
  const user = userEvent.setup()
  answers = [() => json(action({ type: 'ABANDON', newExecutionId: null }))]
  render(<App />)
  await user.click(await screen.findByText('More actions'))
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Stop' }).disabled).toBe(true)
  expect(screen.getAllByText('It is not running')).toHaveLength(2)
  const menu = document.querySelector<HTMLDetailsElement>('.menu')!
  await user.click(screen.getByText('payments'))
  expect(menu.open, 'a click elsewhere closes the menu').toBe(false)
  await user.click(screen.getByText('More actions'))
  await user.click(screen.getByRole('button', { name: 'Abandon' }))
  const dialog = within(screen.getByRole('dialog'))
  expect(dialog.getByText('The job will never run again with the same parameters.')).toBeTruthy()
  const abandon = dialog.getByRole<HTMLButtonElement>('button', { name: 'Abandon' })
  await user.type(dialog.getByLabelText(/to confirm/), 'import')
  expect(abandon.disabled).toBe(true)
  await user.type(dialog.getByLabelText(/to confirm/), 'Payments')
  await user.click(abandon)
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())
  expect(sent[0]!.body).toEqual({ type: 'ABANDON', reason: null, confirmation: 'importPayments' })
  expect(location.hash).toBe('#/run/6')
})

it('repeats a request with a lost answer under the same key, and a refused one under a new key', async () => {
  const user = userEvent.setup()
  answers = [
    () => {
      throw new TypeError('Failed to fetch')
    },
    () => json({ detail: 'Another action is in progress: STOP by anna', code: 'rejected' }, 409),
    () => json({ detail: 'Its node is alive.', code: 'confirmation-required' }, 409),
  ]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  const dialog = within(screen.getByRole('dialog'))
  const restart = dialog.getByRole<HTMLButtonElement>('button', { name: 'Restart' })
  await user.click(restart)
  expect((await dialog.findByRole('alert')).textContent).toContain('You can safely try again')
  await user.click(restart)
  expect(await dialog.findByText('Another action is in progress: STOP by anna')).toBeTruthy()
  await user.click(restart)
  expect(await dialog.findByText('Its node is alive.')).toBeTruthy()
  await waitFor(() => expect(restart.disabled, 'the risk must be confirmed').toBe(true))
  expect(sent[1]!.key).toBe(sent[0]!.key)
  expect(sent[2]!.key).not.toBe(sent[1]!.key)
})

it('keeps the key while nobody knows whether the action was done', async () => {
  const user = userEvent.setup()
  log = [action({ status: 'IN_PROGRESS' })]
  poll = () => json({ detail: 'Slow down' }, 429)
  answers = [() => new Response('', { status: 408 }), () => json(log[0]), () => json({ detail: 'It is completed', code: 'rejected' }, 409)]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  const dialog = within(screen.getByRole('dialog'))
  const restart = dialog.getByRole<HTMLButtonElement>('button', { name: 'Restart' })
  await user.click(restart)
  expect((await dialog.findByRole('alert')).textContent).toContain('it will not be done twice')
  await user.click(restart)
  expect((await dialog.findByText(/Slow down/, undefined, { timeout: 3000 })).textContent).toContain('it will not be done twice')
  await user.click(restart)
  await dialog.findByText('It is completed')
  expect(new Set(sent.map((it) => it.key)).size).toBe(1)
})

it('does not claim that a forbidden action may have been done', async () => {
  const user = userEvent.setup()
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  // A body that promises JSON and is empty, as some proxies send it.
  session = () => new Response('', { status: 403, headers: { 'Content-Type': 'application/json' } })
  const dialog = within(screen.getByRole('dialog'))
  await user.click(dialog.getByRole('button', { name: 'Restart' }))
  expect((await dialog.findByRole('alert')).textContent).toBe('This application does not let you open BatchHarbor')
  expect(sent).toEqual([])
})

it('puts the focus on the menu, where the browser returns it after the dialog', async () => {
  const user = userEvent.setup()
  render(<App />)
  await user.click(await screen.findByText('More actions'))
  await user.click(screen.getByRole('button', { name: 'Abandon' }))
  expect(document.activeElement).toBe(screen.getByText('More actions'))
})

it('asks to confirm again when the risk changes', async () => {
  const user = userEvent.setup()
  answers = [() => json({ detail: 'Its node is alive.', code: 'confirmation-required' }, 409)]
  render(<App />)
  await user.click(await screen.findByText('More actions'))
  await user.click(screen.getByRole('button', { name: 'Abandon' }))
  const dialog = within(screen.getByRole('dialog', { description: /never run again/ }))
  const former = dialog.getByText(/never run again/)
  expect(dialog.queryByRole('alert')).toBeNull()
  await user.type(dialog.getByLabelText('Type importPayments to confirm'), 'importPayments')
  await user.click(dialog.getByRole('button', { name: 'Abandon' }))
  const alert = await dialog.findByRole('alert')
  expect(alert.textContent).toBe('Its node is alive.')
  expect(alert, 'a screen reader notices only a new element').not.toBe(former)
  expect(dialog.getByLabelText<HTMLInputElement>('Type importPayments to confirm').value).toBe('')
  await waitFor(() => expect(dialog.getByRole<HTMLButtonElement>('button', { name: 'Abandon' }).disabled).toBe(true))
})

it('shows why the user cannot act instead of buttons', async () => {
  denial = 'Actions require the role BATCHHARBOR_OPERATOR'
  render(<App />)
  expect(await screen.findByText(denial)).toBeTruthy()
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Restart' })).toBeNull())
})

it('explains a stuck run and offers to recover it', async () => {
  runs[6] = failedImport({
    execution: execution(6, { state: 'STUCK', endedAt: null, durationMs: null }),
    failureCause: null,
    exitMessage: null,
    steps: [step('settle', { status: 'STARTED', endedAt: null, durationMs: null })],
    allowedActions: [deny('STOP', 'Its node is dead'), deny('RESTART', 'Recover it first'), deny('ABANDON', 'x'), allow('RECOVER')],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'The node is gone' })).toBeTruthy()
  expect(screen.getByRole('button', { name: 'Recover' }).className).toBe('is-main')
  const settle = screen.getByRole('rowheader', { name: 'settle' }).closest('tr')!
  expect(cells(settle).slice(0, 3)).toEqual(['Stuck', '', ''])
  expect(settle.querySelector('.tape-silence')).toBeTruthy()
})

it('explains a run whose end was not saved', async () => {
  runs[6] = failedImport({
    execution: execution(6, { state: 'STUCK' }),
    failureCause: null,
    exitMessage: null,
    steps: [step('settle', { status: 'STARTED', endedAt: null, durationMs: null })],
    allowedActions: [deny('STOP', 'It has ended'), deny('RESTART', 'Recover it first'), deny('ABANDON', 'x'), allow('RECOVER')],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'The end was not saved' })).toBeTruthy()
  expect(screen.queryByText(/silent since/)).toBeNull()
  const settle = screen.getByRole('rowheader', { name: 'settle' }).closest('tr')!
  expect(settle.querySelector('.tape-silence')).toBeNull()
})

const manager = (name: string) =>
  step(name, {
    status: 'FAILED',
    exitMessage:
      'org.springframework.batch.core.job.JobExecutionException: Partition handler returned an unsuccessful step\n\tat A.java',
  })

it('names every step with an error of its own', async () => {
  runs[6] = failedImport({
    steps: [
      manager('sync'),
      step('part:a'),
      step('part:b', { id: 2, status: 'FAILED', exitMessage: 'supplier is down' }),
      step('sendReport', { id: 3, status: 'FAILED', exitMessage: 'no mail server' }),
    ],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'Error in part:b, sendReport' })).toBeTruthy()
})

it('blames the step that starts partitions if they are fine', async () => {
  runs[6] = failedImport({
    steps: [step('sync', { status: 'FAILED', exitMessage: 'Timeout occurred before all partitions returned' }), step('part:a'), step('part:b')],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'Error in sync' })).toBeTruthy()
})

it('tells a step from its partitions with the same name', async () => {
  const user = userEvent.setup()
  const complaints = vi.spyOn(console, 'error').mockImplementation(() => {})
  runs[6] = failedImport({
    steps: [step('sync', { id: 1 }), step('sync:a', { id: 2 }), step('sync:b', { id: 3 }), step('clean', { id: 4 }), step('clean', { id: 5 })],
  })
  render(<App />)
  await user.click(await screen.findByRole('button', { name: /sync 2 of 2 partitions done/ }))
  expect(screen.getAllByRole('rowheader').map((it) => it.textContent)).toEqual(
    expect.arrayContaining(['sync', 'sync 2 of 2 partitions done', 'a', 'b', 'clean', 'clean']),
  )
  expect(complaints).not.toHaveBeenCalled()
  complaints.mockRestore()
})

it('opens partitions on demand', async () => {
  const user = userEvent.setup()
  runs[6] = failedImport({
    steps: [manager('sync'), step('part:a'), step('part:b', { status: 'FAILED', exitMessage: 'supplier is down' })],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'Error in part:b' })).toBeTruthy()
  expect(screen.queryByRole('rowheader', { name: 'b' })).toBeNull()
  await user.click(screen.getByRole('button', { name: /part 1 of 2 partitions done/ }))
  expect(screen.getByRole('rowheader', { name: 'b' })).toBeTruthy()
})

it('shows thousands of partitions in pages, the failed ones first', async () => {
  const user = userEvent.setup()
  const parts = Array.from({ length: 1200 }, (_, i) => step(`part:${i + 1}`, { id: i + 1, status: i === 1100 ? 'FAILED' : 'COMPLETED' }))
  runs[6] = failedImport({ steps: parts })
  render(<App />)
  await user.click(await screen.findByRole('button', { name: /part 1,199 of 1,200 partitions done/ }))
  const names = () => [...document.querySelectorAll('.steps th.is-part')].map((it) => it.textContent)
  expect(names()).toHaveLength(500)
  expect(names().slice(0, 3)).toEqual(['1101', '1', '2'])

  await user.click(screen.getByRole('button', { name: 'Show 500 more of 700' }))
  const last = screen.getByRole('button', { name: 'Show 200 more' })
  expect(document.activeElement).toBe(last)
  await user.click(last)
  expect(names()).toHaveLength(1200)
  expect(screen.queryByRole('button', { name: /^Show/ })).toBeNull()
  expect(document.activeElement!.textContent, 'the button is gone, so the focus goes to the first new row').toBe('1000')
  // A slow machine draws so many rows for longer than the usual 5 seconds.
}, 20_000)

it('says that a run does not exist', async () => {
  location.hash = '#/run/77'
  render(<App />)
  expect(await screen.findByText('There is no run 77')).toBeTruthy()
})

it('lists who did what', async () => {
  location.hash = '#/log'
  log = [
    action({ key: 'b', executionId: 5, type: 'ABANDON', status: 'REJECTED', message: 'It is completed', newExecutionId: null }),
    action({ key: 'a', reason: '<b>bold</b>' }),
  ]
  render(<App />)
  const table = await screen.findByRole('table', { name: 'Action log' })
  const [, rejected, restart] = within(table).getAllByRole('row')
  expect(cells(rejected!).slice(1)).toEqual(['operator', '#5, deleted', 'Rejected. It is completed', ''])
  expect(cells(restart!).slice(1)).toEqual(['operator', 'importPayments #6', 'Started run 9', '<b>bold</b>'])
})

it('does not refetch a run when an unrelated job changes in the live stream', async () => {
  sseEnabled = true
  const current = execution(6)
  const other = execution(10, { instanceId: 2, jobName: 'cleanup', state: 'RUNNING', endedAt: null })
  initialDashboard = dashboardOf([other, current])
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'importPayments #6' })).toBeTruthy()
  expect(await screen.findByText('Live')).toBeTruthy()

  const runRequests = () => requests.filter((it) => it === '/api/executions/6').length
  const auditRequests = () => requests.filter((it) => it === '/api/audit?size=50&execution=6').length
  expect(runRequests()).toBe(1)
  expect(auditRequests()).toBe(1)

  const otherDone = execution(10, { instanceId: 2, jobName: 'cleanup', state: 'COMPLETED' })
  const newUnrelated = execution(11, { instanceId: 3, jobName: 'buildReports', state: 'RUNNING', endedAt: null })
  await act(async () => {
    pushDashboard(dashboardOf([newUnrelated, otherDone, current]))
    await new Promise((r) => setTimeout(r, 20))
  })
  expect(runRequests()).toBe(1)
  expect(auditRequests()).toBe(1)
})

it('refetches a run when the live stream changes it or adds an attempt for its instance', async () => {
  sseEnabled = true
  const current = execution(6)
  initialDashboard = dashboardOf([current])
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'importPayments #6' })).toBeTruthy()
  expect(await screen.findByText('Live')).toBeTruthy()

  const abandoned = execution(6, { state: 'ABANDONED' })
  runs[6] = failedImport({ execution: abandoned, attempts: [abandoned] })
  await act(async () => {
    pushDashboard(dashboardOf([abandoned]))
  })
  await waitFor(() => expect(requests.filter((it) => it === '/api/executions/6').length).toBe(2))
  expect(requests.filter((it) => it === '/api/audit?size=50&execution=6').length).toBe(2)
  expect(screen.getAllByRole('status')[0]!.textContent, 'a screen reader tells the new state').toBe('Abandoned')

  const retry = execution(9, { instanceId: 1, state: 'RUNNING', endedAt: null })
  runs[6] = failedImport({ execution: abandoned, attempts: [retry, abandoned], attemptCount: 2 })
  await act(async () => {
    pushDashboard(dashboardOf([retry, abandoned]))
  })
  await waitFor(() => expect(requests.filter((it) => it === '/api/executions/6').length).toBe(3))
  expect(await screen.findByRole('table', { name: 'Attempts' })).toBeTruthy()
})

it('aborts an in-flight poll on visibilitychange and ignores stale late responses', async () => {
  const pending: { signal: AbortSignal; resolve: (value: string) => void }[] = []

  function Probe({ pollKey }: { pollKey: string | null }) {
    const { data } = usePolling<string>(
      pollKey,
      0,
      (signal) =>
        new Promise<string>((resolve) => {
          pending.push({ signal, resolve })
        }),
      60_000,
    )
    return <p data-testid="value">{data ?? 'none'}</p>
  }

  const { rerender } = render(<Probe pollKey="probe" />)
  await waitFor(() => expect(pending).toHaveLength(1))
  expect(pending[0]!.signal.aborted).toBe(false)

  document.dispatchEvent(new Event('visibilitychange'))
  await waitFor(() => expect(pending).toHaveLength(2))
  expect(pending[0]!.signal.aborted).toBe(true)
  expect(pending[1]!.signal.aborted).toBe(false)

  await act(async () => {
    pending[1]!.resolve('fresh')
  })
  expect(screen.getByTestId('value').textContent).toBe('fresh')

  await act(async () => {
    pending[0]!.resolve('stale')
  })
  expect(screen.getByTestId('value').textContent).toBe('fresh')

  rerender(<Probe pollKey={null} />)
  expect(screen.getByTestId('value').textContent).toBe('none')
  rerender(<Probe pollKey="probe" />)
  expect(screen.getByTestId('value').textContent).toBe('none')
})
