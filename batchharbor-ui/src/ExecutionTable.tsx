import type { Ref } from 'react'
import type { Execution, ExecutionState } from './api'
import { durationOf, formatDuration, formatFull, formatStart, silentSince, STATE_LABELS } from './format'
import { runHash } from './route'

const ICONS: Record<ExecutionState, string> = {
  STUCK: 'M8 1.5 15 14H1zM8 6v4M8 11.7v.6',
  FAILED: 'M3.5 3.5l9 9M12.5 3.5l-9 9',
  RUNNING: 'M4.5 2.5v11l9-5.5z',
  STOPPING: 'M5 3v10M11 3v10',
  STOPPED: 'M3.5 3.5h9v9h-9z',
  COMPLETED: 'M2.5 8.5l3.7 3.7L13.5 4',
  ABANDONED: 'M2.5 8h11',
  UNKNOWN: 'M5.5 6a2.5 2.5 0 1 1 3.4 2.3c-.6.3-.9.7-.9 1.5M8 12.4v.6',
}

export function StateLabel({ state }: { state: ExecutionState }) {
  return (
    <span className={`state state-${state}`}>
      <svg viewBox="0 0 16 16" aria-hidden="true">
        <path d={ICONS[state]} />
      </svg>
      {STATE_LABELS[state]}
    </span>
  )
}

interface ExecutionTableProps {
  caption: string
  executions: Execution[]
  now: number
  /** The execution that is open now. */
  currentId?: number
  ref?: Ref<HTMLTableElement>
}

export function ExecutionTable({ caption, executions, now, currentId, ref }: ExecutionTableProps) {
  return (
    <table className="runs" ref={ref} tabIndex={-1}>
      <caption>{caption}</caption>
      <thead>
        <tr>
          <th scope="col">State</th>
          <th scope="col">Job</th>
          <th scope="col" className="number">
            Run
          </th>
          <th scope="col">Started</th>
          <th scope="col">Took</th>
          <th scope="col">Node</th>
        </tr>
      </thead>
      <tbody>
        {executions.map((it) => (
          <tr key={it.id}>
            <td>
              <StateLabel state={it.state} />
            </td>
            <th scope="row">
              {it.id === currentId ? (
                <>
                  <span aria-current="page">{it.jobName}</span> <span className="this-run">this run</span>
                </>
              ) : (
                <a href={runHash(it.id)}>{it.jobName}</a>
              )}
            </th>
            <td className="number">{it.id}</td>
            <td>
              {it.startedAt ? (
                <time dateTime={it.startedAt} title={formatFull(it.startedAt)}>
                  {formatStart(it.startedAt, now)}
                </time>
              ) : (
                'Not started'
              )}
            </td>
            <td>
              <Duration ms={durationOf(it, now)} />
            </td>
            <td>
              <Node execution={it} now={now} />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function Duration({ ms }: { ms: number | null }) {
  return ms !== null && formatDuration(ms)
}

function Node({ execution, now }: { execution: Execution; now: number }) {
  if (!execution.node) {
    return <span className="muted">Not recorded</span>
  }
  const { hostName } = execution.node
  const lastHeartbeatAt = silentSince(execution)
  if (!lastHeartbeatAt) {
    return <>{hostName}</>
  }
  return (
    <>
      {hostName}
      <span className="silent-since"> silent since {formatStart(lastHeartbeatAt, now)}</span>
    </>
  )
}
