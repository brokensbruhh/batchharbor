import { useEffect, useState } from 'react'
import { ForbiddenError, SignedOutError } from './api'

export interface Polled<T> {
  data: T | null
  error: Error | null
}

/**
 * Polls while the tab is visible, preserving the last value on transient errors.
 * Pauses on 401/403 and retries on visibility change.
 *
 * @param key triggers immediate reload on change; null disables polling
 * @param interval fixed delay or function of the latest response
 * @param version triggers reload on change while keeping previous data visible
 */
export function usePolling<T>(
  key: string | null,
  version: number,
  load: (signal: AbortSignal) => Promise<T>,
  interval: number | ((data: T) => number) = 30_000,
): Polled<T> {
  const [state, setState] = useState<Polled<T> & { key: string | null }>({ key, data: null, error: null })

  useEffect(() => {
    if (key === null) {
      return
    }
    const abort = new AbortController()
    let timer: ReturnType<typeof setTimeout> | undefined
    let pause = typeof interval === 'number' ? interval : 5000

    async function tick() {
      clearTimeout(timer)
      if (document.hidden) {
        return
      }
      try {
        const data = await load(abort.signal)
        if (!abort.signal.aborted) {
          setState({ key, data, error: null })
          pause = typeof interval === 'number' ? interval : interval(data)
        }
      } catch (error) {
        if (!abort.signal.aborted) {
          setState((old) => ({ key, data: old.key === key ? old.data : null, error: error as Error }))
        }
        if (error instanceof SignedOutError || error instanceof ForbiddenError) {
          return
        }
      }
      if (!abort.signal.aborted) {
        clearTimeout(timer)
        timer = setTimeout(tick, pause)
      }
    }

    function onVisibilityChange() {
      if (!document.hidden) {
        void tick()
      }
    }

    void tick()
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => {
      abort.abort()
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
    // load and interval may be new functions on every render, the key describes them.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [key, version])

  return state.key === key ? state : { data: null, error: null }
}
