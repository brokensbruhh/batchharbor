import { parseRoute } from './route'
import { runFingerprint } from './RunPage'
import { stepState, toRows } from './steps'
import { STATES, type Dashboard, type Execution, type Step } from './api'
import { describe, expect, it, vi } from 'vitest'
import { needAttention } from './ListPage'
import { NO_FILTERS, parseHash, toHash, toQuery } from './filters'
import { formatDuration, formatStart, formatZone } from './format'
import { retryDelay } from './retry'
import { chooseSpan, toBar } from './Tape'

const NOW = Date.parse('2026-12-22T12:00:00Z')
const DAY = 24 * 3_600_000
const hoursAgo = (hours: number) => new Date(NOW - hours * 3_600_000).toISOString()

function execution(change: Partial<Execution>): Execution {
  return {
    id: 1,
    instanceId: 1,
    jobName: 'cleanup',
    state: 'COMPLETED',
    startedAt: hoursAgo(12),
    endedAt: hoursAgo(6),
    durationMs: 1000,
    node: null,
    ...change,
  }
}

describe('filters', () => {
  it('survive the address', () => {
    const filters = { job: 'a&b=c #1', state: 'STUCK', period: '7d', cursor: 42 } as const
    expect(parseHash(toHash(filters))).toEqual(filters)
    expect(toHash(NO_FILTERS)).toBe('#/')
  })

  it('ignore nonsense in the address', () => {
    expect(parseHash('#/?state=BROKEN&period=constructor&before=-1')).toEqual(NO_FILTERS)
    expect(parseHash('')).toEqual(NO_FILTERS)
  })

  it('become a query', () => {
    expect(toQuery({ ...NO_FILTERS, job: 'x y', state: 'FAILED', cursor: 7 }, NOW, 50)).toBe(
      'executions?size=50&job=x+y&state=FAILED&cursor=7&from=2026-12-21T12%3A00%3A00.000Z',
    )
    expect(toQuery({ ...NO_FILTERS, period: 'all' }, NOW, 50)).toBe('executions?size=50')
    expect(toQuery({ ...NO_FILTERS, state: 'STUCK' }, NOW, 50), 'old stuck jobs stay visible').not.toContain('from')
  })
})

it.each([
  [-5, '0 ms'],
  [840, '840 ms'],
  [59_999, '59 s'],
  [184_000, '3 min 4 s'],
  [7_200_000, '2 h'],
  [7_205_000, '2 h'],
  [90_061_000, '1 d 1 h'],
])('formats %i ms as %s', (ms, text) => {
  expect(formatDuration(ms)).toBe(text)
})

it('shows the date of other days, and the year if it was long ago', () => {
  expect(formatStart(hoursAgo(0), NOW)).toMatch(/^\d\d:\d\d:\d\d$/)
  expect(formatStart(hoursAgo(24 * 60), NOW)).toMatch(/^2[34] Oct, \d\d:\d\d$/)
  expect(formatStart(hoursAgo(24 * 365), NOW)).toMatch(/^2[123] Dec 2025, \d\d:\d\d$/)
  expect(formatStart(hoursAgo(-24 * 365), NOW)).toMatch(/^2[123] Dec 2027, \d\d:\d\d$/)
})

it('names the time zone even if the browser has no short name for it', () => {
  expect(formatZone(NOW)).toMatch(/^[A-Z]/)
  const parts = vi.spyOn(Intl.DateTimeFormat.prototype, 'formatToParts').mockReturnValue([])
  expect(formatZone(NOW)).toBe(new Intl.DateTimeFormat().resolvedOptions().timeZone)
  parts.mockRestore()
})

describe('a bar on the tape', () => {
  it('has the place and the length of the execution', () => {
    expect(toBar(execution({}), NOW, DAY)).toEqual({ left: 50, width: 25, silence: 0 })
  })

  it('is cut at the left edge', () => {
    expect(toBar(execution({ startedAt: hoursAgo(100), endedAt: null, state: 'RUNNING' }), NOW, DAY)).toEqual({
      left: 0,
      width: 100,
      silence: 0,
    })
  })

  it('shows since when the node of a stuck job is silent', () => {
    const node = { hostName: 'app-2', lastHeartbeatAt: hoursAgo(9) }
    expect(toBar(execution({ endedAt: null, state: 'STUCK', node }), NOW, DAY)).toEqual({ left: 50, width: 50, silence: 0.75 })
    const ended = execution({ startedAt: hoursAgo(12), endedAt: hoursAgo(6), state: 'STUCK', node })
    expect(toBar(ended, NOW, DAY), 'the node is alive, only the end was not saved').toEqual({ left: 50, width: 25, silence: 0 })
  })

  it('does not exist before the start and outside of the tape', () => {
    expect(toBar(execution({ startedAt: null }), NOW, DAY)).toBeNull()
    expect(toBar(execution({ startedAt: hoursAgo(30), endedAt: hoursAgo(29) }), NOW, DAY)).toBeNull()
  })
})

describe('the span of the tape', () => {
  const started = (...hours: number[]) => hours.map((it, id) => execution({ id, startedAt: hoursAgo(it) }))

  it('fits the data', () => {
    expect(chooseSpan([], false, NOW).label).toBe('Last 10 min')
    expect(chooseSpan(started(0.1), false, NOW).label).toBe('Last 10 min')
    expect(chooseSpan(started(0.1, 2), false, NOW).label).toBe('Last 6 hours')
    expect(chooseSpan(started(1, 23.9), false, NOW).label).toBe('Last 24 hours')
  })

  it('does not show hours that were not loaded', () => {
    expect(chooseSpan(started(0.1, 2), true, NOW).label).toBe('Last hour')
    expect(chooseSpan(started(0.01, 0.02), true, NOW).label).toBe('Last 10 min')
  })
})

it('stuck executions come before jobs that failed last time', () => {
  const stuck = execution({ id: 1, state: 'STUCK' })
  const jobs = [execution({ id: 2 }), execution({ id: 3, state: 'FAILED' }), execution({ id: 9, state: 'UNKNOWN' }), stuck]
  expect(needAttention({ stuck: [stuck], jobs }).map((it) => it.id)).toEqual([1, 9, 3])
})

it.each([
  ['', { page: 'list' }],
  ['#/?state=STUCK', { page: 'list' }],
  ['#/run/42', { page: 'run', id: 42 }],
  ['#/run/0', { page: 'list' }],
  ['#/run/1e3', { page: 'list' }],
  ['#/log', { page: 'log', cursor: null }],
  ['#/log?before=7', { page: 'log', cursor: 7 }],
  ['#/log?before=x', { page: 'log', cursor: null }],
])('address %s leads to %o', (hash, route) => {
  expect(parseRoute(hash)).toEqual(route)
})

it('a step left in STARTED is as alive as its job', () => {
  expect((['RUNNING', 'STUCK', 'FAILED'] as const).map((it) => stepState('STARTED', it))).toEqual(['RUNNING', 'STUCK', 'UNKNOWN'])
  expect(stepState('COMPLETED', 'STUCK')).toBe('COMPLETED')
})

const step = (name: string, change: Partial<Step> = {}): Step => ({
  id: 1,
  name,
  status: 'COMPLETED',
  startedAt: '2026-12-22T10:00:00Z',
  endedAt: '2026-12-22T10:00:10Z',
  durationMs: 10_000,
  read: 10,
  written: 9,
  filtered: 0,
  skipped: 1,
  commits: 1,
  rollbacks: 0,
  exitMessage: null,
  ...change,
})

it('partitions are one row, also when some were done by an earlier run', () => {
  const rows = toRows({
    execution: execution({ state: 'FAILED' }),
    doneEarlier: [
      { name: 'sync:p10', executionId: 1 },
      { name: 'check', executionId: 1 },
    ],
    steps: [
      step('manager', { status: 'FAILED' }),
      step('sync:p9', { status: 'FAILED', endedAt: '2026-12-22T10:00:30Z' }),
      step('sync:p2'),
      step('lonely:p1'),
    ],
  })
  expect(rows.map((it) => it.name)).toEqual(['check', 'manager', 'sync', 'lonely:p1'])
  expect(rows[0]).toMatchObject({ doneIn: 1, state: 'COMPLETED' })
  expect(rows[2]).toMatchObject({ state: 'FAILED', read: 20, written: 18, skipped: 2, durationMs: 30_000 })
  expect(rows[2]!.parts.map((it) => [it.name, it.doneIn])).toEqual([
    ['p9', null],
    ['p2', null],
    ['p10', 1],
  ])
})

it('only different partitions are one row, and the steps keep their order', () => {
  const rows = toRows({
    execution: execution({}),
    doneEarlier: [{ name: 'check', executionId: 1 }],
    steps: [
      step('sync', { id: 1 }),
      step('sync:a', { id: 2 }),
      step('sync:b', { id: 3 }),
      // A flow may lead to the same step twice.
      step('load:file', { id: 4 }),
      step('clean', { id: 5 }),
      step('load:file', { id: 6 }),
      step('clean', { id: 7 }),
    ],
  })
  expect(rows.map((it) => [it.name, it.parts.length])).toEqual([
    ['check', 0],
    ['sync', 0],
    ['sync', 2],
    ['load:file', 0],
    ['clean', 0],
    ['load:file', 0],
    ['clean', 0],
  ])
  const ids = rows.flatMap((it) => [it.id, ...it.parts.map((part) => part.id)])
  expect(new Set(ids).size).toBe(9)
})

it('shows a run with 200,000 partitions', () => {
  const steps = Array.from({ length: 200_000 }, (_, id) => step(`sync:p${id}`, { id }))
  expect(toRows({ execution: execution({}), doneEarlier: [], steps })[0]).toMatchObject({ read: 2_000_000, durationMs: 10_000 })
})

it('asks a silent server less and less often', () => {
  const random = vi.spyOn(Math, 'random').mockReturnValue(0.5)
  expect([1, 2, 3, 4, 5, 6, 2000].map(retryDelay)).toEqual([5000, 10_000, 20_000, 40_000, 60_000, 60_000, 60_000])
  random.mockReturnValue(0)
  expect(retryDelay(1)).toBe(3750)
  random.mockRestore()
})

it('20,000 partitions in random order do not freeze the page', () => {
  const steps = Array.from({ length: 20_000 }, (_, i) => step(`sync:p${(i * 7919) % 20_000}`))
  const start = performance.now()
  const [sync] = toRows({ execution: execution({ state: 'COMPLETED' }), doneEarlier: [], steps })
  expect(performance.now() - start).toBeLessThan(1000)
  expect(sync!.parts.slice(0, 3).map((it) => it.name)).toEqual(['p0', 'p1', 'p2'])
})

describe('runFingerprint', () => {
  const counts = Object.fromEntries(STATES.map((s) => [s, 0])) as Dashboard['counts']
  const dash = (jobs: Execution[], recent: Execution[], stuck: Execution[] = []): Dashboard => ({
    counts,
    jobs,
    recent: { items: recent, nextCursor: null },
    stuck,
  })

  it('ignores unrelated executions and live heartbeat ticks, but tracks stuck heartbeats and new attempts', () => {
    expect(runFingerprint(null, 6, 1)).toBeNull()

    const run6 = execution({ id: 6, instanceId: 1, state: 'RUNNING', endedAt: null, node: { hostName: 'app-1', lastHeartbeatAt: hoursAgo(2) } })
    const run6Beat = execution({ id: 6, instanceId: 1, state: 'RUNNING', endedAt: null, node: { hostName: 'app-1', lastHeartbeatAt: hoursAgo(1) } })
    const other = execution({ id: 10, instanceId: 2, jobName: 'other', state: 'FAILED' })

    const base = runFingerprint(dash([run6], [run6, other]), 6, 1)
    expect(runFingerprint(dash([run6Beat, other], [other, run6Beat]), 6, 1)).toBe(base)

    const run6Starting = execution({ id: 6, instanceId: 1, state: 'RUNNING', startedAt: null, endedAt: null, node: { hostName: 'app-1', lastHeartbeatAt: hoursAgo(2) } })
    expect(runFingerprint(dash([run6Starting], [run6Starting]), 6, 1)).not.toBe(base)

    const attempt9 = execution({ id: 9, instanceId: 1, state: 'RUNNING', endedAt: null })
    expect(runFingerprint(dash([attempt9], [attempt9, run6]), 6, 1)).not.toBe(base)

    const stuck1 = execution({ id: 6, instanceId: 1, state: 'STUCK', endedAt: null, node: { hostName: 'app-1', lastHeartbeatAt: hoursAgo(2) } })
    const stuck2 = execution({ id: 6, instanceId: 1, state: 'STUCK', endedAt: null, node: { hostName: 'app-1', lastHeartbeatAt: hoursAgo(1) } })
    expect(runFingerprint(dash([], [], [stuck1]), 6, 1)).not.toBe(runFingerprint(dash([], [], [stuck2]), 6, 1))
  })
})
