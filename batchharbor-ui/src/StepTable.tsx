import { useMemo, useState } from 'react'
import type { Details, Execution } from './api'
import { StateLabel } from './ExecutionTable'
import { formatDuration, formatNumber, isActive, silentSince } from './format'
import { runHash } from './route'
import { earliest, latest, toRows, type StepRow } from './steps'

/** Partitions shown at once: every row is drawn again each second. The ones with problems come first. */
const PAGE = 500

interface Window {
  start: number
  end: number
  /** Last heartbeat timestamp for stuck executions; hatch the bar after this point. */
  silentSince: number | null
}

function windowOf(execution: Execution, rows: StepRow[], now: number): Window {
  const start = earliest([execution.startedAt ? Date.parse(execution.startedAt) : now, ...rows.flatMap((it) => it.startedAt ?? [])])
  const end = latest([execution.endedAt ? Date.parse(execution.endedAt) : now, ...rows.flatMap((it) => it.endedAt ?? [])])
  const lastHeartbeatAt = silentSince(execution)
  return {
    start,
    end: Math.max(end, start + 1),
    silentSince: lastHeartbeatAt ? Date.parse(lastHeartbeatAt) : null,
  }
}

const takeFocus = (element: HTMLElement | null) => element?.focus()

export function StepTable({ details, now }: { details: Details; now: number }) {
  // How many partitions of each step are shown.
  const [shown, setShown] = useState(new Map<string, number>())
  // The last click removes the button that shows more, so the focus goes to the first new partition.
  const [focused, setFocused] = useState<string | null>(null)
  // The clock ticks every second, but the steps change only when they are loaded again.
  const rows = useMemo(() => toRows(details), [details])
  if (rows.length === 0) {
    return (
      <section>
        <h3>Steps</h3>
        <p className="muted">No step has started.</p>
      </section>
    )
  }
  const time = windowOf(details.execution, rows, now)
  const show = (id: string, count: number, partToFocus: string | null = null) => {
    setShown(new Map(shown).set(id, count))
    setFocused(partToFocus)
  }
  const isLive = isActive(details.execution.state)
  return (
    <table className="steps">
      <caption>Steps</caption>
      <thead>
        <tr>
          <th scope="col">State</th>
          <th scope="col">Step</th>
          <th scope="col" className="when">
            When
          </th>
          <th scope="col">Took</th>
          <th scope="col" className="number">
            Read
          </th>
          <th scope="col" className="number">
            Written
          </th>
        </tr>
      </thead>
      <tbody>
        {rows.flatMap((row) => {
          const count = shown.get(row.id) ?? 0
          const hidden = row.parts.length - count
          return [
            <Row key={row.id} row={row} time={time} isLive={isLive}>
              {row.parts.length > 0 ? (
                <button className="partitions" aria-expanded={count > 0} onClick={() => show(row.id, count > 0 ? 0 : PAGE)}>
                  {row.name} <span className="muted">{countParts(row.parts)}</span>
                </button>
              ) : (
                row.name
              )}
            </Row>,
            ...row.parts.slice(0, count).map((part) => (
              <Row key={part.id} row={part} time={time} isLive={isLive} isPart isFocused={part.id === focused}>
                {part.name}
              </Row>
            )),
            count > 0 && hidden > 0 && (
              <tr key={`more:${row.id}`}>
                <td />
                <td colSpan={5} className="is-part">
                  <button onClick={() => show(row.id, count + PAGE, hidden > PAGE ? null : row.parts[count]!.id)}>
                    Show {Math.min(PAGE, hidden)} more{hidden > PAGE && ` of ${formatNumber(hidden)}`}
                  </button>
                </td>
              </tr>
            ),
          ]
        })}
      </tbody>
    </table>
  )
}

function countParts(parts: StepRow[]): string {
  const done = parts.filter((it) => it.state === 'COMPLETED').length
  return `${formatNumber(done)} of ${formatNumber(parts.length)} partitions done`
}

interface RowProps {
  row: StepRow
  time: Window
  isLive: boolean
  isPart?: boolean
  isFocused?: boolean
  children: React.ReactNode
}

function Row({ row, time, isLive, isPart, isFocused, children }: RowProps) {
  const name = (
    <>
      <td>
        <StateLabel state={row.state} />
      </td>
      <th
        scope="row"
        className={isPart ? 'is-part' : undefined}
        tabIndex={isFocused ? -1 : undefined}
        ref={isFocused ? takeFocus : undefined}
      >
        {children}
      </th>
    </>
  )
  if (row.doneIn !== null) {
    return (
      <tr className="is-done-earlier">
        {name}
        <td colSpan={4}>
          Not repeated, done in run <a href={runHash(row.doneIn)}>{row.doneIn}</a>
        </td>
      </tr>
    )
  }
  const end = row.endedAt ?? time.end
  const took = isLive && row.endedAt === null && row.startedAt !== null ? end - row.startedAt : row.durationMs
  const notes = [
    [row.filtered, 'filtered'],
    [row.skipped, 'skipped'],
    [row.rollbacks, row.rollbacks === 1 ? 'rollback' : 'rollbacks'],
  ] as const
  const length = time.end - time.start
  const silence =
    row.state === 'STUCK' && row.startedAt !== null && time.silentSince !== null
      ? (end - Math.max(time.silentSince, row.startedAt)) / Math.max(end - row.startedAt, 1)
      : 0
  return (
    <tr>
      {name}
      <td className="when">
        {row.startedAt !== null && (
          <span className="step-track">
            <span
              className={`tape-bar state-${row.state}`}
              style={{
                left: `min(${((row.startedAt - time.start) / length) * 100}%, 100% - 4px)`,
                width: `${(Math.max(end - row.startedAt, 0) / length) * 100}%`,
              }}
            >
              {silence > 0 && <span className="tape-silence" style={{ width: `${silence * 100}%` }} />}
            </span>
          </span>
        )}
      </td>
      <td data-label="Took">{took !== null && formatDuration(took)}</td>
      <td className="number" data-label="Read">
        {formatNumber(row.read)}
      </td>
      <td className="number" data-label="Written">
        {formatNumber(row.written)}
        {notes.map(
          ([count, label]) =>
            count > 0 && (
              <small key={label}>
                {formatNumber(count)} {label}
              </small>
            ),
        )}
      </td>
    </tr>
  )
}
