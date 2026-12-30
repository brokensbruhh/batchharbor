import type { Execution, ExecutionState } from './api'

export const STATE_LABELS: Record<ExecutionState, string> = {
  STUCK: 'Stuck',
  FAILED: 'Failed',
  RUNNING: 'Running',
  STOPPING: 'Stopping',
  STOPPED: 'Stopped',
  COMPLETED: 'Completed',
  ABANDONED: 'Abandoned',
  UNKNOWN: 'Unknown',
}

const time = new Intl.DateTimeFormat('en-GB', { hour: '2-digit', minute: '2-digit', second: '2-digit' })
const dayAndTime = new Intl.DateTimeFormat('en-GB', { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })
const dayOfYear = new Intl.DateTimeFormat('en-GB', { dateStyle: 'medium', timeStyle: 'short' })
const mark = new Intl.DateTimeFormat('en-GB', { hour: '2-digit', minute: '2-digit' })
const number = new Intl.NumberFormat('en-GB')
const full = new Intl.DateTimeFormat('en-GB', { dateStyle: 'full', timeStyle: 'long' })
const zone = new Intl.DateTimeFormat('en-GB', { timeZoneName: 'short' })

const HALF_A_YEAR = 182 * 24 * 3_600_000

/** Only the time for today, the date as well for other days, and the year if it is half a year away. */
export function formatStart(iso: string, now: number): string {
  const date = new Date(iso)
  if (date.toDateString() === new Date(now).toDateString()) {
    return time.format(date)
  }
  return (Math.abs(now - date.getTime()) > HALF_A_YEAR ? dayOfYear : dayAndTime).format(date)
}

/** Time zone of the browser, for example "GMT+5". In summer it may be another one. */
export function formatZone(now: number): string {
  return zone.formatToParts(now).find((it) => it.type === 'timeZoneName')?.value ?? zone.resolvedOptions().timeZone
}

export function formatMark(at: number): string {
  return mark.format(new Date(at))
}

export function formatNumber(value: number): string {
  return number.format(value)
}

export function formatFull(iso: string): string {
  return full.format(new Date(iso))
}

export function isActive(state: ExecutionState): boolean {
  return state === 'RUNNING' || state === 'STOPPING'
}

/** Last heartbeat of a dead node. A stuck run that has an end was lost while its node is alive. */
export function silentSince({ state, node, endedAt }: Execution): string | null {
  return state === 'STUCK' && node && !endedAt ? node.lastHeartbeatAt : null
}

/** Duration in milliseconds (computed live while running), or null if unknown. */
export function durationOf(execution: Execution, now: number): number | null {
  if (isActive(execution.state) && execution.startedAt) {
    return Math.max(0, now - Date.parse(execution.startedAt))
  }
  return execution.durationMs
}

/** Two units are enough: "2 h 5 min", "3 min 4 s", "840 ms". */
export function formatDuration(ms: number): string {
  if (ms < 1000) {
    return `${Math.max(0, Math.round(ms))} ms`
  }
  const units: [string, number][] = [
    ['d', 86_400],
    ['h', 3600],
    ['min', 60],
    ['s', 1],
  ]
  let rest = Math.floor(ms / 1000)
  const first = units.findIndex(([, size]) => rest >= size)
  return units
    .slice(first, first + 2)
    .map(([name, size]) => {
      const count = Math.floor(rest / size)
      rest %= size
      return count > 0 ? `${count} ${name}` : ''
    })
    .filter(Boolean)
    .join(' ')
}
