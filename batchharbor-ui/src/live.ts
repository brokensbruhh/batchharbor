import { useEffect, useState } from 'react'
import { ForbiddenError, get, readEvents, SignedOutError, type Dashboard, type Update } from './api'

/** Fallback to GET /dashboard if an intervening proxy buffers the SSE stream. */
const FIRST_MESSAGE_MS = 5000

/** Watchdog timeout; server sends keepalive ticks every ~5 s. */
const SILENCE_MS = 30_000

const RETRY_MS = 5000

export interface Live {
  dashboard: Dashboard | null
  /** Incremented on each dashboard change. */
  version: number
  /** Server clock minus client clock (ms). */
  clockOffset: number
  error: Error | null
}

/** Subscribes to live dashboard updates, retaining the last snapshot on transient errors. */
export function useLive(): Live {
  const [live, setLive] = useState<Live>({ dashboard: null, version: 0, clockOffset: 0, error: null })

  useEffect(() => {
    let abort = new AbortController()

    function onUpdate({ now, stale, dashboard }: Update) {
      const clockOffset = Date.parse(now) - Date.now()
      const error = stale ? new Error('The server cannot read the database, see the application log') : null
      setLive((old) =>
        dashboard
          ? { dashboard, version: old.version + 1, clockOffset, error }
          : { ...old, clockOffset, error },
      )
    }

    // Close the SSE stream while hidden to free HTTP/1.1 connection slots,
    // and reconnect on return (e.g. after re-authenticating in another tab).
    function connect() {
      abort.abort()
      if (!document.hidden) {
        abort = new AbortController()
        void follow(abort.signal, onUpdate, (error) => setLive((old) => ({ ...old, error })))
      }
    }

    connect()
    document.addEventListener('visibilitychange', connect)
    return () => {
      abort.abort()
      document.removeEventListener('visibilitychange', connect)
    }
  }, [])

  return live
}

/** Stays connected until the signal aborts or the user loses access. */
async function follow(signal: AbortSignal, onUpdate: (update: Update) => void, onError: (error: Error) => void) {
  while (!signal.aborted) {
    let streamed = false
    try {
      await readStream(signal, (update) => {
        streamed = true
        onUpdate(update)
      })
    } catch (error) {
      if (stopsOn(error, signal, onError)) {
        return
      }
    }
    if (!streamed) {
      try {
        const update = await get<Update>('dashboard', signal)
        if (!signal.aborted) {
          onUpdate(update)
        }
      } catch (error) {
        if (stopsOn(error, signal, onError)) {
          return
        }
        onError(error as Error)
      }
    }
    // Jitter reconnect delay to avoid a thundering herd after server restarts.
    await sleep(streamed ? 500 + Math.random() * 1000 : RETRY_MS, signal)
  }
}

function stopsOn(error: unknown, signal: AbortSignal, onError: (error: Error) => void): boolean {
  if (signal.aborted) {
    return true
  }
  if (error instanceof SignedOutError || error instanceof ForbiddenError) {
    onError(error)
    return true
  }
  return false
}

async function readStream(signal: AbortSignal, onUpdate: (update: Update) => void) {
  if (signal.aborted) {
    return
  }
  const abort = new AbortController()
  const stop = () => abort.abort()
  let silence = setTimeout(stop, FIRST_MESSAGE_MS)
  signal.addEventListener('abort', stop)
  try {
    await readEvents('events', abort.signal, (data) => {
      clearTimeout(silence)
      silence = setTimeout(stop, SILENCE_MS)
      if (!signal.aborted) {
        onUpdate(JSON.parse(data) as Update)
      }
    })
  } finally {
    clearTimeout(silence)
    signal.removeEventListener('abort', stop)
    // Also closes the connection if a message could not be read.
    stop()
  }
}

function sleep(ms: number, signal: AbortSignal): Promise<void> {
  if (signal.aborted) {
    return Promise.resolve()
  }
  return new Promise((resolve) => {
    const timer = setTimeout(done, ms)
    function done() {
      clearTimeout(timer)
      signal.removeEventListener('abort', done)
      resolve()
    }
    signal.addEventListener('abort', done)
  })
}

/** Returns the current timestamp, updating at 1 Hz while visible so active durations tick live. */
export function useTicking(): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const update = () => {
      if (!document.hidden) {
        setNow(Date.now())
      }
    }
    const timer = setInterval(update, 1000)
    document.addEventListener('visibilitychange', update)
    return () => {
      clearInterval(timer)
      document.removeEventListener('visibilitychange', update)
    }
  }, [])
  return now
}
