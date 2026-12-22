import { ACTION_LABELS } from './actions'
import type { Action, ActionList } from './api'
import { formatFull, formatStart } from './format'
import { runHash } from './route'

interface ActionTableProps {
  caption: string
  list: ActionList
  now: number
  /** Whether to tell which execution it was about. */
  showRun?: boolean
}

export function ActionTable({ caption, list, now, showRun }: ActionTableProps) {
  return (
    <table className="log">
      <caption>{caption}</caption>
      <thead>
        <tr>
          <th scope="col">When</th>
          <th scope="col">User</th>
          <th scope="col">Action</th>
          {showRun && <th scope="col">Run</th>}
          <th scope="col">Result</th>
          <th scope="col">Reason</th>
        </tr>
      </thead>
      <tbody>
        {list.items.map((it) => (
          <tr key={it.key}>
            <td>
              <time dateTime={it.requestedAt} title={formatFull(it.requestedAt)}>
                {formatStart(it.requestedAt, now)}
              </time>
            </td>
            <td>{it.user}</td>
            <th scope="row">{ACTION_LABELS[it.type]}</th>
            {showRun && (
              <td>
                <Run id={it.executionId} jobName={list.jobNames[it.executionId]} />
              </td>
            )}
            <td>
              <Result action={it} />
            </td>
            <td>{it.reason}</td>
          </tr>
        ))}
      </tbody>
    </table>
  )
}

function Run({ id, jobName }: { id: number; jobName: string | undefined }) {
  return jobName ? (
    <a href={runHash(id)}>
      {jobName} #{id}
    </a>
  ) : (
    <span className="muted">#{id}, deleted</span>
  )
}

function Result({ action }: { action: Action }) {
  switch (action.status) {
    case 'IN_PROGRESS':
      return 'In progress'
    case 'SUCCEEDED':
      return action.newExecutionId === null ? (
        'Done'
      ) : (
        <>
          Started run <a href={runHash(action.newExecutionId)}>{action.newExecutionId}</a>
        </>
      )
    case 'FAILED':
      return <span className="problem">Failed. {action.message}</span>
    case 'REJECTED':
      return <>Rejected. {action.message}</>
  }
}
