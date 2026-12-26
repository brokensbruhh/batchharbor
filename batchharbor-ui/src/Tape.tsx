import type { Execution } from './api'
import { durationOf, formatDuration, formatMark, formatStart, silentSince, STATE_LABELS } from './format'
import { runHash } from './route'

const MINUTE = 60_000

/** The tape shows the longest of these spans that has data, so a new system does not look empty. */
export const SPANS = [
  { label: 'Last 10 min', ms: 10 * MINUTE, markMs: 2 * MINUTE },
  { label: 'Last hour', ms: 60 * MINUTE, markMs: 10 * MINUTE },
  { label: 'Last 6 hours', ms: 360 * MINUTE, markMs: 60 * MINUTE },
  { label: 'Last 24 hours', ms: 1440 * MINUTE, markMs: 180 * MINUTE },
] as const

export type Span = (typeof SPANS)[number]

/**
 * @param recent the newest executions
 * @param hasMore there are older ones that were not loaded. Then the tape must not reach further
 * back than the loaded data, or it would show quiet hours that were not quiet
 */
export function chooseSpan(recent: Execution[], hasMore: boolean, now: number): Span {
  const starts = recent.filter((it) => it.startedAt).map((it) => Date.parse(it.startedAt!))
  const age = now - Math.min(now, ...starts)
  if (hasMore) {
    return SPANS.findLast((it) => it.ms <= age) ?? SPANS[0]
  }
  return SPANS.find((it) => it.ms >= age) ?? SPANS[SPANS.length - 1]!
}

interface Bar {
  left: number
  width: number
  /** Fraction of the bar after the last heartbeat (hatched). */
  silence: number
}

/** Position of an execution on the tape in percent, null if it is outside. */
export function toBar(execution: Execution, now: number, spanMs: number): Bar | null {
  if (!execution.startedAt) {
    return null
  }
  const windowStart = now - spanMs
  const start = Math.max(Date.parse(execution.startedAt), windowStart)
  const end = Math.min(execution.endedAt ? Date.parse(execution.endedAt) : now, now)
  if (end < windowStart || start > now) {
    return null
  }
  let silence = 0
  const lastHeartbeatAt = silentSince(execution)
  if (lastHeartbeatAt && end > start) {
    const lastSeen = Math.max(Date.parse(lastHeartbeatAt), start)
    silence = Math.min(Math.max((end - lastSeen) / (end - start), 0), 1)
  }
  return { left: ((start - windowStart) / spanMs) * 100, width: ((end - start) / spanMs) * 100, silence }
}

function timeMarks(now: number, span: Span): { left: number; label: string }[] {
  // Marks stand on round local times.
  const offset = new Date(now).getTimezoneOffset() * MINUTE
  const marks = []
  for (let at = Math.floor((now - offset) / span.markMs) * span.markMs + offset; at > now - span.ms; at -= span.markMs) {
    const left = 100 - ((now - at) / span.ms) * 100
    if (left > 3 && left < 97) {
      marks.push({ left, label: formatMark(at) })
    }
  }
  return marks
}

interface TapeProps {
  /** Newest first. */
  recent: Execution[]
  hasMore: boolean
  /** Stuck executions of any age. */
  stuck: Execution[]
  now: number
}

/** One lane per job, time goes from left to right. */
export function Tape({ recent, hasMore, stuck, now }: TapeProps) {
  const span = chooseSpan(recent, hasMore, now)
  const executions = new Map([...recent, ...stuck].map((it) => [it.id, it])).values()
  const lanes = new Map<string, { execution: Execution; bar: Bar }[]>()
  for (const execution of executions) {
    const bar = toBar(execution, now, span.ms)
    if (bar) {
      const lane = lanes.get(execution.jobName) ?? []
      lane.push({ execution, bar })
      lanes.set(execution.jobName, lane)
    }
  }
  if (lanes.size === 0) {
    return null
  }
  const names = [...lanes.keys()].sort()
  return (
    <figure className="tape" aria-label={`${span.label}: when each job ran. The list below has the same data`}>
      <div className="tape-lanes" aria-hidden="true">
        {names.map((name) => (
          <div className="tape-lane" key={name}>
            <span className="tape-name" title={name}>
              {name}
            </span>
            <div className="tape-track">
              {lanes.get(name)!.map(({ execution, bar }) => (
                <a
                  key={execution.id}
                  href={runHash(execution.id)}
                  tabIndex={-1}
                  className={`tape-bar state-${execution.state}`}
                  style={{ left: `min(${bar.left}%, 100% - 4px)`, width: `${bar.width}%` }}
                  title={describe(execution, now)}
                >
                  {bar.silence > 0 && <span className="tape-silence" style={{ width: `${bar.silence * 100}%` }} />}
                </a>
              ))}
            </div>
          </div>
        ))}
      </div>
      <div className="tape-foot" aria-hidden="true">
        <span className="tape-span">{span.label}</span>
        <div className="tape-ruler">
          {timeMarks(now, span).map((mark) => (
            <span key={mark.label} style={{ left: `${mark.left}%` }}>
              {mark.label}
            </span>
          ))}
        </div>
      </div>
    </figure>
  )
}

function describe(execution: Execution, now: number): string {
  const parts = [`#${execution.id} ${STATE_LABELS[execution.state]}`, `started ${formatStart(execution.startedAt!, now)}`]
  const duration = durationOf(execution, now)
  if (duration !== null) {
    parts.push(formatDuration(duration))
  }
  const lastHeartbeatAt = silentSince(execution)
  if (lastHeartbeatAt) {
    parts.push(`${execution.node?.hostName} silent since ${formatStart(lastHeartbeatAt, now)}`)
  }
  return parts.join(', ')
}
