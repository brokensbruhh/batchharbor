import { useEffect, useRef } from 'react'
import { get, STATES, type Dashboard, type Execution, type ExecutionList } from './api'
import { ExecutionTable } from './ExecutionTable'
import { ignoresPeriod, NO_FILTERS, PERIODS, toHash, toQuery, useFilters, type Filters, type Period } from './filters'
import { STATE_LABELS } from './format'
import { LoadError } from './LoadError'
import type { Live } from './live'
import { Tape } from './Tape'
import { usePolling } from './usePolling'

const PAGE_SIZE = 50
const PERIOD_LABELS: Record<Period, string> = { '24h': 'Last 24 hours', '7d': 'Last 7 days', '30d': 'Last 30 days', all: 'All time' }

/** Everything stuck, and jobs whose latest execution went wrong. */
export function needAttention(dashboard: Pick<Dashboard, 'jobs' | 'stuck'>): Execution[] {
  const broken = dashboard.jobs.filter((it) => it.state === 'FAILED' || it.state === 'UNKNOWN')
  return [...dashboard.stuck, ...broken.sort((a, b) => b.id - a.id)]
}

export function ListPage({ live, now }: { live: Live; now: number }) {
  const [filters, setFilters] = useFilters()
  const { dashboard } = live
  // The dashboard already has the first page, so an ordinary console asks for nothing else.
  const isInDashboard = toHash(filters) === toHash(NO_FILTERS)
  const loaded = usePolling(isInDashboard ? null : JSON.stringify(filters), live.version, (signal) =>
    get<ExecutionList>(toQuery(filters, now, PAGE_SIZE), signal),
  )
  const list = isInDashboard ? dashboard && firstPage(dashboard.recent) : loaded.data
  const isFirstView = !filters.job && !filters.state && !filters.cursor
  const attention = dashboard && isFirstView ? needAttention(dashboard) : []
  const stuckCount = dashboard?.counts.STUCK ?? 0

  useEffect(() => {
    document.title = stuckCount > 0 ? `(${stuckCount} stuck) BatchHarbor` : 'BatchHarbor'
  }, [stuckCount])

  const table = useRef<HTMLTableElement>(null)
  const isTurned = useRef(false)
  const isLoaded = list !== null
  useEffect(() => {
    // The buttons are under the list, and the next page has to be read from its top.
    if (isTurned.current && table.current) {
      isTurned.current = false
      table.current.scrollIntoView()
      table.current.focus({ preventScroll: true })
    }
  }, [filters.cursor, isLoaded])
  const turnTo = (cursor: number | null) => {
    isTurned.current = true
    setFilters({ cursor })
  }
  const filter = (change: Partial<Filters>) => {
    // The page may have failed to load, and the focus has to stay on the filter.
    isTurned.current = false
    setFilters(change)
  }

  return (
    <>
      {dashboard && (
        <Tape
          recent={dashboard.recent.items}
          hasMore={dashboard.recent.nextCursor !== null}
          stuck={dashboard.stuck}
          now={now}
        />
      )}
      {attention.length > 0 && <ExecutionTable caption="Needs attention" executions={attention} now={now} />}
      <FilterBar filters={filters} dashboard={dashboard} onChange={filter} />
      <LoadError error={loaded.error} live={live} />
      {list && list.items.length > 0 && (
        <ExecutionTable caption={filters.cursor ? 'Earlier executions' : 'Executions'} executions={list.items} now={now} ref={table} />
      )}
      {list && list.items.length === 0 && <Empty filters={filters} hasHistory={(dashboard?.jobs.length ?? 0) > 0} />}
      {list && (filters.cursor || list.nextCursor) && (
        <nav aria-label="Pages">
          {filters.cursor && <button onClick={() => turnTo(null)}>Back to newest</button>}
          {list.nextCursor && <button onClick={() => turnTo(list.nextCursor)}>Show earlier</button>}
        </nav>
      )}
    </>
  )
}

function firstPage(recent: ExecutionList): ExecutionList {
  const items = recent.items.slice(0, PAGE_SIZE)
  return recent.items.length > PAGE_SIZE ? { items, nextCursor: items[PAGE_SIZE - 1]!.id } : recent
}

interface FilterBarProps {
  filters: Filters
  dashboard: Dashboard | null
  onChange: (change: Partial<Filters>) => void
}

function FilterBar({ filters, dashboard, onChange }: FilterBarProps) {
  const counts = dashboard?.counts
  const anyTime = ignoresPeriod(filters.state)
  const names = new Set(dashboard?.jobs.map((it) => it.jobName))
  if (filters.job) {
    names.add(filters.job)
  }
  return (
    <section className="filters" aria-label="Filters">
      <div className="state-filter" role="group" aria-label="State, with counts for the last 24 hours">
        {STATES.filter((it) => (counts?.[it] ?? 0) > 0 || it === filters.state).map((it) => (
          <button
            key={it}
            className={`state-${it}`}
            aria-pressed={filters.state === it}
            onClick={() => onChange({ state: filters.state === it ? null : it })}
          >
            {STATE_LABELS[it]} <b>{counts?.[it] ?? 0}</b>
          </button>
        ))}
      </div>
      <div className="selects">
        <label>
          Job
          <select value={filters.job ?? ''} onChange={(event) => onChange({ job: event.target.value || null })}>
            <option value="">All jobs</option>
            {[...names].sort().map((name) => (
              <option key={name}>{name}</option>
            ))}
          </select>
        </label>
        <label>
          Started
          <select
            value={anyTime ? 'all' : filters.period}
            disabled={anyTime}
            title={anyTime ? 'Unfinished executions are listed whatever their age' : undefined}
            onChange={(event) => onChange({ period: event.target.value as Period })}>
            {(Object.keys(PERIODS) as Period[]).map((it) => (
              <option key={it} value={it}>
                {PERIOD_LABELS[it]}
              </option>
            ))}
          </select>
        </label>
      </div>
    </section>
  )
}

function Empty({ filters, hasHistory }: { filters: Filters; hasHistory: boolean }) {
  if (!hasHistory) {
    return (
      <div className="empty">
        <h2>No job has run yet</h2>
        <p>
          If jobs did run, Spring Batch probably keeps their history in memory. Add <code>spring-boot-starter-batch-jdbc</code>{' '}
          to store it in the database.
        </p>
      </div>
    )
  }
  return (
    <div className="empty">
      <h2>Nothing matches these filters</h2>
      <p>
        <a href="#/">Clear filters</a>
        {filters.period !== 'all' && (
          <>
            {' or '}
            <a href="#/?period=all">show all time</a>
          </>
        )}
      </p>
    </div>
  )
}
