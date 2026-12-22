import { STATES, type ExecutionState } from './api'
import { parseId, useHash } from './route'

export const PERIODS = { '24h': 24, '7d': 24 * 7, '30d': 24 * 30, all: null } as const

export type Period = keyof typeof PERIODS

export interface Filters {
  job: string | null
  state: ExecutionState | null
  period: Period
  /** Show executions older than this id. */
  cursor: number | null
}

export const NO_FILTERS: Filters = { job: null, state: null, period: '24h', cursor: null }

/** An execution stuck for a week must not be hidden by "last 24 hours". */
export function ignoresPeriod(state: ExecutionState | null): boolean {
  return state === 'STUCK' || state === 'RUNNING' || state === 'STOPPING'
}

/** Filters live in the address, so a link shows the same list and Back works. */
export function parseHash(hash: string): Filters {
  const params = new URLSearchParams(hash.replace(/^#\/?\??/, ''))
  const state = params.get('state')
  const period = params.get('period')
  return {
    job: params.get('job') || null,
    state: STATES.find((it) => it === state) ?? null,
    period: period !== null && Object.hasOwn(PERIODS, period) ? (period as Period) : NO_FILTERS.period,
    cursor: parseId(params.get('before')),
  }
}

export function toHash(filters: Filters): string {
  const params = new URLSearchParams()
  if (filters.job) params.set('job', filters.job)
  if (filters.state) params.set('state', filters.state)
  if (filters.period !== NO_FILTERS.period) params.set('period', filters.period)
  if (filters.cursor) params.set('before', String(filters.cursor))
  const query = params.toString()
  return query ? '#/?' + query : '#/'
}

export function toQuery(filters: Filters, now: number, size: number): string {
  const params = new URLSearchParams({ size: String(size) })
  if (filters.job) params.set('job', filters.job)
  if (filters.state) params.set('state', filters.state)
  if (filters.cursor) params.set('cursor', String(filters.cursor))
  const hours = PERIODS[filters.period]
  if (hours !== null && !ignoresPeriod(filters.state)) {
    params.set('from', new Date(now - hours * 3_600_000).toISOString())
  }
  return 'executions?' + params
}

export function useFilters(): [Filters, (change: Partial<Filters>) => void] {
  const filters = parseHash(useHash())
  // Any other list starts from its newest execution.
  return [filters, (change) => (location.hash = toHash({ ...filters, cursor: null, ...change }))]
}
