import { useEffect, useRef, useState, type FormEvent } from 'react'
import { act, ApiError, ForbiddenError, get, SignedOutError, type Action, type ActionDecision, type ActionType, type Execution } from './api'
import { sleep } from './retry'
import { runHash } from './route'

export const ACTION_LABELS: Record<ActionType, string> = {
  RESTART: 'Restart',
  STOP: 'Stop',
  RECOVER: 'Recover',
  ABANDON: 'Abandon',
}

const CONSEQUENCES: Record<ActionType, string> = {
  RESTART:
    'Completed steps are normally skipped. The others go on from the last saved position, or start again if they do not save one.',
  STOP: 'The job stops as soon as it has saved the data it is working on. You can restart it later.',
  RECOVER: 'The run is marked as failed, because its node is gone. Nothing starts by itself: restart it after that.',
  ABANDON: 'Use it when the work is not needed any more.',
}

/** Abandon is last and never the main button: it cannot be undone. */
const ORDER: ActionType[] = ['RESTART', 'STOP', 'RECOVER', 'ABANDON']

interface ActionBarProps {
  execution: Execution
  decisions: ActionDecision[]
  /** Why this user cannot do anything, null if they can. */
  denial: string | null
  onDone: () => void
}

/** Server-side ActionPolicy owns eligibility; this component only renders the decisions. */
export function ActionBar({ execution, decisions, denial, onDone }: ActionBarProps) {
  const [chosen, setChosen] = useState<ActionDecision | null>(null)
  const menu = useRef<HTMLDetailsElement>(null)
  useEffect(() => {
    const onPointerDown = (event: Event) => {
      if (menu.current && !menu.current.contains(event.target as Node)) {
        menu.current.open = false
      }
    }
    document.addEventListener('pointerdown', onPointerDown)
    return () => document.removeEventListener('pointerdown', onPointerDown)
  }, [])
  if (denial) {
    return <p className="muted denial">{denial}</p>
  }
  const sorted = ORDER.flatMap((type) => decisions.find((it) => it.type === type) ?? [])
  const main = sorted.find((it) => it.allowed && it.type !== 'ABANDON')
  const choose = (decision: ActionDecision) => {
    if (menu.current!.open) {
      menu.current!.open = false
      // The dialog gives the focus back to where it was, and a button of a closed menu cannot take it.
      menu.current!.querySelector('summary')!.focus()
    }
    setChosen(decision)
  }
  return (
    <div className="actions">
      {main && (
        <button className="is-main" onClick={() => choose(main)}>
          {ACTION_LABELS[main.type]}
        </button>
      )}
      <details
        ref={menu}
        className="menu"
        onBlur={(event) => {
          if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) {
            event.currentTarget.open = false
          }
        }}
        onKeyDown={(event) => {
          if (event.key === 'Escape') {
            event.currentTarget.open = false
            event.currentTarget.querySelector('summary')!.focus()
          }
        }}
      >
        <summary>{main ? 'More actions' : 'Actions'}</summary>
        <ul>
          {sorted
            .filter((it) => it !== main)
            .map((it) => (
              <li key={it.type}>
                <button disabled={!it.allowed} aria-describedby={it.reason ? 'why-not-' + it.type : undefined} onClick={() => choose(it)}>
                  {ACTION_LABELS[it.type]}
                </button>
                {it.reason && <small id={'why-not-' + it.type}>{it.reason}</small>}
              </li>
            ))}
        </ul>
      </details>
      {chosen && (
        <ActionDialog
          key={chosen.type}
          execution={execution}
          decision={sorted.find((it) => it.type === chosen.type) ?? chosen}
          onClose={() => setChosen(null)}
          onDone={(action) => {
            onDone()
            if (action.newExecutionId !== null) {
              location.hash = runHash(action.newExecutionId)
            }
          }}
        />
      )}
    </div>
  )
}

/** Avoid crypto.randomUUID(), which requires a secure context (HTTPS/localhost). */
function newKey(): string {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), (it) => it.toString(16).padStart(2, '0')).join('')
}

/** Deterministic client/business rejection where the action was definitely not executed. */
function isRefusal(status: number): boolean {
  return status < 500 && status !== 408 && status !== 429
}

interface ActionDialogProps {
  execution: Execution
  decision: ActionDecision
  onClose: () => void
  onDone: (action: Action) => void
}

function ActionDialog({ execution, decision, onClose, onDone }: ActionDialogProps) {
  const dialog = useRef<HTMLDialogElement>(null)
  const closed = useRef<AbortSignal>(null)
  // The same key is sent again after a lost answer, so that nothing is done twice.
  const key = useRef(newKey())
  const [newWarning, setNewWarning] = useState<string | null>(null)
  const [reason, setReason] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [isBusy, setBusy] = useState(false)
  const label = ACTION_LABELS[decision.type]
  const warning = newWarning ?? decision.warning
  // Belongs to the warning it was typed under: a new risk has to be confirmed again.
  const [typed, setTyped] = useState({ text: '', warning })
  const confirmation = typed.warning === warning ? typed.text : ''

  useEffect(() => {
    const abort = new AbortController()
    closed.current = abort.signal
    // React runs effects twice during development.
    if (!dialog.current!.open) {
      dialog.current!.showModal()
    }
    return () => abort.abort()
  }, [])

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    const signal = closed.current!
    let isAccepted = false
    try {
      let action = await act(execution.id, key.current, {
        type: decision.type,
        reason: reason.trim() || null,
        confirmation: warning ? confirmation.trim() : null,
      })
      isAccepted = true
      while (action.status === 'IN_PROGRESS') {
        await sleep(1000, signal)
        signal.throwIfAborted()
        action = await get<Action>('actions/' + key.current, signal)
      }
      signal.throwIfAborted()
      if (action.status === 'SUCCEEDED') {
        dialog.current!.close()
        onDone(action)
        return
      }
      key.current = newKey()
      setError(action.message ?? 'The action failed, see the application log')
    } catch (error) {
      if (signal.aborted) {
        // The dialog is closed. The result is in the action log.
        return
      }
      if (error instanceof ApiError && !isAccepted && isRefusal(error.status)) {
        key.current = newKey()
        if (error.code === 'confirmation-required') {
          setNewWarning(error.message)
        } else {
          setError(error.message)
        }
      } else if (error instanceof SignedOutError) {
        setError('You are signed out. Reload the page and sign in')
      } else if (error instanceof ForbiddenError) {
        setError(error.message)
      } else {
        setError(`${(error as Error).message}. The action may have been done. You can safely try again: it will not be done twice.`)
      }
    }
    setBusy(false)
  }

  return (
    <dialog ref={dialog} onClose={onClose} aria-labelledby="action-title" aria-describedby="action-text">
      <form onSubmit={(event) => void submit(event)}>
        <h2 id="action-title">
          {label} {execution.jobName} #{execution.id}?
        </h2>
        <div id="action-text">
          <p>{CONSEQUENCES[decision.type]}</p>
          {decision.note && <p>{decision.note}</p>}
          {warning && (
            // A screen reader announces an alert when it appears, not when its text changes.
            <p key={warning} className="warning" role={newWarning ? 'alert' : undefined}>
              {warning}
            </p>
          )}
        </div>
        {warning && (
          <label>
            <span>
              Type <b>{execution.jobName}</b> to confirm
            </span>
            <input value={confirmation} autoComplete="off" spellCheck={false} onChange={(event) => setTyped({ text: event.target.value, warning })} />
          </label>
        )}
        <label>
          <span>Reason for the action log, optional</span>
          <input value={reason} maxLength={500} autoComplete="off" onChange={(event) => setReason(event.target.value)} />
        </label>
        {error && (
          <p className="problem" role="alert">
            {error}
          </p>
        )}
        <div className="dialog-buttons">
          <button type="button" onClick={() => dialog.current!.close()}>
            Close
          </button>
          <button className="is-main" disabled={isBusy || (warning !== null && confirmation.trim() !== execution.jobName)}>
            {label}
          </button>
        </div>
      </form>
    </dialog>
  )
}
