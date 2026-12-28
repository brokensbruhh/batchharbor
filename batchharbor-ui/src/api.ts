export const STATES = [
  'STUCK',
  'FAILED',
  'RUNNING',
  'STOPPING',
  'STOPPED',
  'COMPLETED',
  'ABANDONED',
  'UNKNOWN',
] as const

export type ExecutionState = (typeof STATES)[number]

export interface Execution {
  id: number
  instanceId: number
  jobName: string
  state: ExecutionState
  startedAt: string | null
  endedAt: string | null
  durationMs: number | null
  node: { hostName: string; lastHeartbeatAt: string } | null
}

export interface ExecutionList {
  items: Execution[]
  nextCursor: number | null
}

/** What the first screen shows. */
export interface Dashboard {
  counts: Record<ExecutionState, number>
  jobs: Execution[]
  recent: ExecutionList
  stuck: Execution[]
}

export interface Update {
  now: string
  /** The server cannot read the database now. */
  stale: boolean
  /** Null if it has not changed. */
  dashboard: Dashboard | null
}

export interface Session {
  user: string | null
  canAct: boolean
  denial: string | null
  csrf: { headerName: string; token: string } | null
}

/** Step of one execution. Partitions are steps too, named "step:partition". */
export interface Step {
  id: number
  name: string
  /** Status in Spring Batch. */
  status: string
  startedAt: string | null
  endedAt: string | null
  durationMs: number | null
  read: number
  written: number
  filtered: number
  skipped: number
  commits: number
  rollbacks: number
  exitMessage: string | null
}

export type ActionType = 'STOP' | 'RESTART' | 'ABANDON' | 'RECOVER'

export interface ActionDecision {
  type: ActionType
  allowed: boolean
  /** Why it is not allowed. */
  reason: string | null
  /** What may go wrong. Then the user has to type the name of the job. */
  warning: string | null
  /** What is good to know before that. There is nothing to confirm. */
  note: string | null
}

export interface Details {
  execution: Execution
  exitCode: string | null
  failureCause: string | null
  exitMessage: string | null
  parameters: { name: string; type: string; value: string | null; identifying: boolean; masked: boolean }[]
  steps: Step[]
  /** Steps that this execution does not repeat. */
  doneEarlier: { name: string; executionId: number }[]
  /** The newest executions of the same job instance, newest first. */
  attempts: Execution[]
  /** Which attempt this one is, starting from 1. */
  attempt: number
  /** May be more than there are in the list. */
  attemptCount: number
  allowedActions: ActionDecision[]
}

export interface Action {
  key: string
  executionId: number
  type: ActionType
  status: 'IN_PROGRESS' | 'SUCCEEDED' | 'FAILED' | 'REJECTED'
  user: string
  reason: string | null
  warning: string | null
  message: string | null
  newExecutionId: number | null
  requestedAt: string
  finishedAt: string | null
}

export interface ActionList {
  items: Action[]
  /** Names of the jobs by execution id, without deleted executions. */
  jobNames: Record<number, string>
  nextCursor: number | null
}

/** The session has ended, so only signing in again helps. */
export class SignedOutError extends Error {}

/** Authenticated user lacks the viewer/operator role (re-login will not help). */
export class ForbiddenError extends Error {}

/** The server has refused the request. */
export class ApiError extends Error {
  constructor(
    message: string,
    readonly status: number,
    readonly code: string | null,
  ) {
    super(message)
  }
}

/** Calls the API. The path is relative, because the console may live under any address. */
async function request(path: string, accept: string, init: RequestInit = {}): Promise<Response> {
  const response = await fetch('api/' + path, {
    ...init,
    // A redirect can only lead to a sign-in page.
    redirect: 'manual',
    // Spring Security answers 401 to such requests instead of opening the browser's own dialog.
    headers: { Accept: accept, 'X-Requested-With': 'XMLHttpRequest', ...init.headers },
  })
  if (response.type === 'opaqueredirect' || response.status === 401) {
    throw new SignedOutError()
  }
  const type = response.headers.get('Content-Type') ?? ''
  if (!response.ok) {
    // A proxy may cut the answer off, the status still tells what happened.
    const problem: { detail?: string; code?: string | null } = type.includes('json') ? await response.json().catch(() => ({})) : {}
    if (response.status === 403 && !init.method) {
      throw new ForbiddenError(problem.detail ?? 'This application does not let you open BatchHarbor')
    }
    throw new ApiError(problem.detail ?? `The server answered ${response.status}`, response.status, problem.code ?? null)
  }
  if (!type.includes(accept)) {
    throw new Error('The server gave an unexpected answer')
  }
  return response
}

export async function get<T>(path: string, signal?: AbortSignal): Promise<T> {
  return (await (await request(path, 'application/json', { signal })).json()) as T
}

/** @param key a new one for every action: the server does not repeat an action with the same key */
export async function act(
  executionId: number,
  key: string,
  body: { type: ActionType; reason: string | null; confirmation: string | null },
): Promise<Action> {
  // The token may have changed since the page was opened.
  const { csrf } = await get<Session>('session')
  const response = await request(`executions/${executionId}/actions`, 'application/json', {
    method: 'POST',
    body: JSON.stringify(body),
    headers: {
      'Content-Type': 'application/json',
      'Idempotency-Key': key,
      ...(csrf && { [csrf.headerName]: csrf.token }),
    },
  })
  return (await response.json()) as Action
}

/**
 * Consumes an SSE stream via fetch so HTTP 401/403 status codes remain distinguishable
 * (native EventSource hides error status codes).
 */
export async function readEvents(path: string, signal: AbortSignal, onMessage: (data: string) => void): Promise<void> {
  const response = await request(path, 'text/event-stream', { signal })
  const reader = response.body!.pipeThrough(new TextDecoderStream()).getReader()
  let rest = ''
  for (;;) {
    const { done, value } = await reader.read()
    if (done) {
      return
    }
    const raw = rest + value
    const trailingCr = raw.endsWith('\r')
    const body = (trailingCr ? raw.slice(0, -1) : raw).replace(/\r\n?/g, '\n')
    const events = body.split('\n\n')
    rest = events.pop()! + (trailingCr ? '\r' : '')
    for (const event of events) {
      const data = event.split('\n').filter((line) => line.startsWith('data:'))
      if (data.length > 0) {
        onMessage(data.map((line) => line.slice(5)).join('\n'))
      }
    }
  }
}
