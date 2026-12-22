import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Action, ActionDecision, Details, Execution, Step } from './api'
import { App } from './App'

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

const allow = (type: ActionDecision['type'], warning: string | null = null) => ({ type, allowed: true, reason: null, warning })
const deny = (type: ActionDecision['type'], reason: string) => ({ type, allowed: false, reason, warning: null })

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

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } })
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
      allowedActions: [deny('STOP', 'It is not running'), deny('RESTART', 'It is completed')],
    }),
  }
  vi.stubGlobal('fetch', async (url: string, init: RequestInit) => {
    const { pathname, searchParams } = new URL(url, 'http://x/')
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

it('waits for an action that takes long', async () => {
  const user = userEvent.setup()
  answers = [() => json(action({ status: 'IN_PROGRESS', newExecutionId: null }), 202)]
  log = [action()]
  render(<App />)
  await user.click(await screen.findByRole('button', { name: 'Restart' }))
  await user.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Restart' }))
  expect(await screen.findByRole('heading', { name: 'importPayments #9' }, { timeout: 3000 })).toBeTruthy()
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

it('asks to confirm again when the risk changes', async () => {
  const user = userEvent.setup()
  answers = [() => json({ detail: 'Its node is alive.', code: 'confirmation-required' }, 409)]
  render(<App />)
  await user.click(await screen.findByText('More actions'))
  await user.click(screen.getByRole('button', { name: 'Abandon' }))
  const dialog = within(screen.getByRole('dialog'))
  await user.type(dialog.getByLabelText('Type importPayments to confirm'), 'importPayments')
  await user.click(dialog.getByRole('button', { name: 'Abandon' }))
  expect(await dialog.findByText('Its node is alive.')).toBeTruthy()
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

it('opens partitions on demand', async () => {
  const user = userEvent.setup()
  runs[6] = failedImport({
    steps: [
      step('sync', { status: 'FAILED', exitMessage: 'manager' }),
      step('part:a'),
      step('part:b', { status: 'FAILED', exitMessage: 'supplier is down' }),
    ],
  })
  render(<App />)
  expect(await screen.findByRole('heading', { name: 'Error in part:b' })).toBeTruthy()
  expect(screen.queryByRole('rowheader', { name: 'b' })).toBeNull()
  await user.click(screen.getByRole('button', { name: /part 1 of 2 partitions done/ }))
  expect(screen.getByRole('rowheader', { name: 'b' })).toBeTruthy()
})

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
