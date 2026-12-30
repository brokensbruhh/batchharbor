import { useEffect, useState } from 'react'
import { ActionBar } from './actions'
import { ActionTable } from './ActionTable'
import { ApiError, get, type ActionList, type Dashboard, type Details, type Execution } from './api'
import { ExecutionTable, StateLabel } from './ExecutionTable'
import { durationOf, formatDuration, formatFull, formatStart, isActive, silentSince } from './format'
import { LoadError } from './LoadError'
import type { Live } from './live'
import { stepState } from './steps'
import { StepTable } from './StepTable'
import { usePolling } from './usePolling'

/**
 * Counters of a running step change all the time, and the live stream does not carry them.
 * With thousands of partitions this is megabytes, so such a run is loaded less often.
 */
const pauseAfter = ({ execution, steps }: Details) =>
  isActive(execution.state) ? Math.min(Math.max(2000, steps.length), 30_000) : 30_000

interface RunPageProps {
  id: number
  live: Live
  now: number
  denial: string | null
}

/** Fingerprints dashboard entries for this run or its job instance so unrelated updates skip refetches. */
export function runFingerprint(dashboard: Dashboard | null, id: number, instanceId: number | null): string | null {
  if (!dashboard) {
    return null
  }
  const byId = new Map<number, Execution>()
  for (const list of [dashboard.jobs, dashboard.recent.items, dashboard.stuck]) {
    for (const it of list) {
      if (it.id === id || (instanceId !== null && it.instanceId === instanceId)) {
        byId.set(it.id, it)
      }
    }
  }
  return [...byId.values()]
    .sort((a, b) => a.id - b.id)
    .map((it) => {
      const heartbeat = silentSince(it) ?? ''
      return `${it.id}|${it.state}|${it.startedAt ?? ''}|${it.endedAt ?? ''}|${it.node?.hostName ?? ''}|${heartbeat}`
    })
    .join('\n')
}

function hasUnseenAttempt(dashboard: Dashboard, instanceId: number, attempts: Execution[]): boolean {
  const newest = attempts[0]?.id ?? 0
  return [dashboard.jobs, dashboard.recent.items, dashboard.stuck].some((list) =>
    list.some((it) => it.instanceId === instanceId && it.id > newest),
  )
}

export function RunPage({ id, live, now, denial }: RunPageProps) {
  const [changes, setChanges] = useState(0)
  const [seen, setSeen] = useState<{ id: number; instanceId: number | null; fingerprint: string | null; count: number }>(() => ({
    id,
    instanceId: null,
    fingerprint: runFingerprint(live.dashboard, id, null),
    count: 0,
  }))
  const version = seen.count + changes
  const { data, error } = usePolling(`run/${id}`, version, (signal) => get<Details>('executions/' + id, signal), pauseAfter)
  const log = usePolling(`run/${id}/log`, version, (signal) => get<ActionList>(`audit?size=50&execution=${id}`, signal))
  const instanceId = data?.execution.instanceId ?? null
  const fingerprint = runFingerprint(live.dashboard, id, instanceId)
  const idFingerprint = runFingerprint(live.dashboard, id, null)
  const unseenAttempt =
    live.dashboard !== null && instanceId !== null && data !== null && hasUnseenAttempt(live.dashboard, instanceId, data.attempts)
  const jobName = data?.execution.jobName

  if (seen.id !== id) {
    setSeen({ id, instanceId, fingerprint, count: 0 })
  } else if (fingerprint !== null) {
    if (seen.fingerprint === null) {
      setSeen({ id, instanceId, fingerprint, count: unseenAttempt ? seen.count + 1 : seen.count })
    } else if (seen.instanceId === null && instanceId !== null) {
      const changed = idFingerprint !== seen.fingerprint || unseenAttempt
      setSeen({ id, instanceId, fingerprint, count: changed ? seen.count + 1 : seen.count })
    } else if (seen.fingerprint !== fingerprint) {
      setSeen({ id, instanceId, fingerprint, count: seen.count + 1 })
    }
  }

  useEffect(() => {
    document.title = `${jobName ? jobName + ' ' : ''}#${id} – BatchHarbor`
  }, [jobName, id])

  if (error instanceof ApiError && error.status === 404) {
    return (
      <div className="empty">
        <h2>There is no run {id}</h2>
        <p>
          Its history may have been deleted. <a href="#/">Show all executions</a>
        </p>
      </div>
    )
  }
  if (!data) {
    return <LoadError error={error} live={live} />
  }
  const { execution, attempts, attempt, attemptCount } = data
  return (
    <>
      <section className="run-head">
        <div>
          <h2>
            {execution.jobName} <span className="muted">#{id}</span>
          </h2>
          <p>
            <span role="status">
              <StateLabel state={execution.state} />
            </span>
            {attemptCount > 1 && (
              <span>
                Attempt {attempt} of {attemptCount}
              </span>
            )}
            <Times execution={execution} now={now} />
          </p>
        </div>
        <ActionBar execution={execution} decisions={data.allowedActions} denial={denial} onDone={() => setChanges((it) => it + 1)} />
      </section>
      <LoadError error={error} live={live} />
      <Silence execution={execution} now={now} />
      <Failure details={data} />
      <StepTable key={id} details={data} now={now} />
      {attemptCount > 1 && (
        <ExecutionTable
          caption={attemptCount > attempts.length ? `Attempts, last ${attempts.length} of ${attemptCount}` : 'Attempts'}
          executions={attempts}
          now={now}
          currentId={id}
        />
      )}
      <Parameters details={data} />
      {log.data && log.data.items.length > 0 && <ActionTable caption="Actions" list={log.data} now={now} />}
    </>
  )
}

function Times({ execution, now }: { execution: Execution; now: number }) {
  const duration = durationOf(execution, now)
  return (
    <>
      {execution.startedAt && (
        <span>
          Started{' '}
          <time dateTime={execution.startedAt} title={formatFull(execution.startedAt)}>
            {formatStart(execution.startedAt, now)}
          </time>
        </span>
      )}
      {duration !== null && <span>Took {formatDuration(duration)}</span>}
      {execution.node && <span>Node {execution.node.hostName}</span>}
    </>
  )
}

function Silence({ execution, now }: { execution: Execution; now: number }) {
  if (execution.state !== 'STUCK' || !execution.node) {
    return null
  }
  if (execution.endedAt) {
    return (
      <section className="panel state-STUCK">
        <h3>The end was not saved</h3>
        <p>
          The job ended at {formatStart(execution.endedAt, now)}, but Spring Batch could not save that. Recover it to mark it as
          failed, then restart it.
        </p>
      </section>
    )
  }
  return (
    <section className="panel state-STUCK">
      <h3>The node is gone</h3>
      <p>
        {execution.node.hostName} has been silent since {formatStart(execution.node.lastHeartbeatAt, now)}. The job will not
        finish by itself. Recover it to mark it as failed, then restart it.
      </p>
    </section>
  )
}

/** Spring Batch writes it to the step that starts partitions if one of them has failed. */
const PARTITION_FAILED = 'Partition handler returned an unsuccessful step'

function Failure({ details }: { details: Details }) {
  const { execution, failureCause, steps } = details
  const isBroken = execution.state === 'FAILED' || execution.state === 'UNKNOWN' || execution.state === 'ABANDONED'
  if (!isBroken) {
    return null
  }
  const failed = steps.filter((it) => stepState(it.status, execution.state) === 'FAILED')
  const own = failed.filter((it) => !it.exitMessage?.includes(PARTITION_FAILED))
  const culprits = own.some((it) => it.name.includes(':')) ? own : failed
  const trace = culprits.find((it) => it.exitMessage)?.exitMessage ?? details.exitMessage
  if (!failureCause && !trace) {
    return execution.state === 'ABANDONED' ? null : (
      <section className="panel state-FAILED">
        <h3>No error was recorded</h3>
        <p>The node probably died before it could write one.</p>
      </section>
    )
  }
  const names = culprits.slice(0, 3).map((it) => it.name)
  const where = names.length > 0 ? ` in ${names.join(', ')}${culprits.length > 3 ? ` and ${culprits.length - 3} more` : ''}` : ''
  const cause = failureCause ?? trace!.split('\n', 1)[0]!
  return (
    <section className="panel state-FAILED">
      <h3>Error{where}</h3>
      <p className="cause">{cause}</p>
      <Copy text={[`${execution.jobName} #${execution.id}${where}`, cause, trace].filter(Boolean).join('\n\n')} />
      {trace && (
        <details>
          <summary>Stack trace</summary>
          <pre tabIndex={0}>{trace}</pre>
        </details>
      )}
    </section>
  )
}

function Copy({ text }: { text: string }) {
  const [result, setResult] = useState<string | null>(null)
  async function copy() {
    try {
      // Browsers offer it only over HTTPS and on localhost.
      await navigator.clipboard.writeText(text)
      setResult('Copied')
    } catch {
      setResult('This browser does not allow copying here. Select the text instead')
    }
  }
  return (
    <p className="copy">
      <button onClick={() => void copy()}>Copy error</button> <span role="status">{result}</span>
    </p>
  )
}

function Parameters({ details }: { details: Details }) {
  return (
    <section>
      <h3>Parameters</h3>
      {details.parameters.length === 0 ? (
        <p className="muted">Started without parameters.</p>
      ) : (
        <dl className="parameters">
          {details.parameters.map((it) => (
            <div key={it.name}>
              <dt>{it.name}</dt>
              <dd>
                {it.value ?? <span className="muted">null</span>}
                {it.masked && <span className="muted"> hidden by BatchHarbor</span>}
              </dd>
            </div>
          ))}
        </dl>
      )}
    </section>
  )
}
