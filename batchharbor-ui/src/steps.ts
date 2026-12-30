import { STATES, type Details, type Execution, type ExecutionState, type Step } from './api'
import { isActive } from './format'

/** One line of the step table: a step, or all partitions of a step together. */
export interface StepRow {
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
    name: it.name,
    doneIn: it.executionId,
    state: 'COMPLETED',
    startedAt: null,
    endedAt: null,
    durationMs: null,
  }))
  const isPart = (it: StepRow) => it.name.includes(':')
  const rows = new Map<string, StepRow[]>()
  // Partitions done earlier join the rest of their step, wherever it is.
  for (const row of [...done.filter((it) => !isPart(it)), ...steps.map((it) => toRow(it, execution)), ...done.filter(isPart)]) {
    const key = isPart(row) ? row.name.slice(0, row.name.indexOf(':') + 1) : row.name
    const found = rows.get(key)
    if (found) {
      found.push(row)
    } else {
      rows.set(key, [row])
    }
  }
  return [...rows].flatMap(([key, found]) => (key.endsWith(':') && found.length > 1 ? [toGroup(key.slice(0, -1), found)] : found))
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
