import { STATES, type Details, type Execution, type ExecutionState, type Step } from './api'
import { isActive } from './format'

/** One line of the step table: a step, or all partitions of a step together. */
export interface StepRow {
  /** The names repeat: a flow may lead to a step twice, and a step may be called like its partitions. */
  id: string
  name: string
  /** Execution that completed the step earlier, null if this one works on it. */
  doneIn: number | null
  state: ExecutionState
  startedAt: number | null
  /** Null while active or when end time is unknown. */
  endedAt: number | null
  /** Null if unknown, for example because the node died right after the start. */
  durationMs: number | null
  read: number
  written: number
  filtered: number
  skipped: number
  rollbacks: number
  exitMessage: string | null
  parts: StepRow[]
}

/** Spring Batch leaves a step in STARTED when its node dies. */
export function stepState(status: string, execution: ExecutionState): ExecutionState {
  if (status === 'STARTING' || status === 'STARTED' || status === 'STOPPING') {
    if (execution === 'STUCK') {
      return 'STUCK'
    }
    return !isActive(execution) ? 'UNKNOWN' : status === 'STOPPING' ? 'STOPPING' : 'RUNNING'
  }
  return STATES.find((it) => it === status) ?? 'UNKNOWN'
}

const NOTHING = { read: 0, written: 0, filtered: 0, skipped: 0, rollbacks: 0, exitMessage: null, parts: [] }

function toRow(step: Step, execution: Execution): StepRow {
  return {
    ...step,
    id: `step:${step.id}`,
    doneIn: null,
    state: stepState(step.status, execution.state),
    startedAt: step.startedAt ? Date.parse(step.startedAt) : null,
    endedAt: step.endedAt ? Date.parse(step.endedAt) : null,
    parts: [],
  }
}

/** Partitions are steps named "step:partition". A step split into hundreds of them is one row. */
export function toRows({ execution, steps, doneEarlier }: Pick<Details, 'execution' | 'steps' | 'doneEarlier'>): StepRow[] {
  const done = doneEarlier.map((it): StepRow => ({
    ...NOTHING,
    id: `done:${it.name}`,
    name: it.name,
    doneIn: it.executionId,
    state: 'COMPLETED',
    startedAt: null,
    endedAt: null,
    durationMs: null,
  }))
  const isPart = (it: StepRow) => it.name.includes(':')
  const stepOf = (it: StepRow) => it.name.slice(0, it.name.indexOf(':'))
  // Partitions done earlier join the rest of their step, wherever it is.
  const rows = [...done.filter((it) => !isPart(it)), ...steps.map((it) => toRow(it, execution)), ...done.filter(isPart)]
  const groups = new Map<string, StepRow[]>()
  for (const row of rows.filter(isPart)) {
    const parts = groups.get(stepOf(row))
    if (parts) {
      parts.push(row)
    } else {
      groups.set(stepOf(row), [row])
    }
  }
  for (const [name, parts] of groups) {
    // One step, maybe started several times.
    if (parts.every((it) => it.name === parts[0]!.name)) {
      groups.delete(name)
    }
  }
  return rows.flatMap((row) => {
    const parts = isPart(row) ? groups.get(stepOf(row)) : undefined
    if (!parts) {
      return [row]
    }
    return row === parts[0] ? [toGroup(stepOf(row), parts)] : []
  })
}

/** Much faster than localeCompare with the same options. */
const byName = new Intl.Collator('en', { numeric: true })

/** Sort failed/stuck partitions ahead of completed ones. */
function alarm({ state }: StepRow): number {
  return state === 'COMPLETED' ? STATES.length : STATES.indexOf(state)
}

/** Math.min(...values) runs out of stack on a hundred thousand values. */
export const earliest = (moments: number[]) => moments.reduce((a, b) => Math.min(a, b))

export const latest = (moments: number[]) => moments.reduce((a, b) => Math.max(a, b))

function toGroup(name: string, parts: StepRow[]): StepRow {
  const sum = (field: 'read' | 'written' | 'filtered' | 'skipped' | 'rollbacks') => parts.reduce((total, it) => total + it[field], 0)
  const mine = parts.filter((it) => it.startedAt !== null)
  const startedAt = mine.length > 0 ? earliest(mine.map((it) => it.startedAt!)) : null
  const endedAt = mine.length > 0 && mine.every((it) => it.endedAt !== null) ? latest(mine.map((it) => it.endedAt!)) : null
  return {
    id: `group:${name}`,
    name,
    doneIn: null,
    // Pick highest-severity non-completed partition state, otherwise COMPLETED.
    state: STATES.find((state) => state !== 'COMPLETED' && parts.some((it) => it.state === state)) ?? 'COMPLETED',
    startedAt,
    endedAt,
    durationMs: startedAt !== null && endedAt !== null && mine.some((it) => it.durationMs !== null) ? endedAt - startedAt : null,
    read: sum('read'),
    written: sum('written'),
    filtered: sum('filtered'),
    skipped: sum('skipped'),
    rollbacks: sum('rollbacks'),
    exitMessage: null,
    parts: parts
      .map((it) => ({ ...it, name: it.name.slice(name.length + 1) }))
      .sort((a, b) => alarm(a) - alarm(b) || byName.compare(a.name, b.name)),
  }
}
