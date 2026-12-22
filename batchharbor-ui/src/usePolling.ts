import { useEffect, useState } from 'react'
import { ForbiddenError, SignedOutError } from './api'

export interface Polled<T> {
  data: T | null
  error: Error | null
}

/**
 * Polls while the tab is visible and keeps the last value if a request fails.
 * Stops on 401/403 until the tab becomes visible again.
 *
 * @param key reloads when it changes, or stops polling when null
 * @param interval delay in ms, or a function of the latest response
 * @param version reloads when it changes without clearing the previous data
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
  }, [key, version])

  return state.key === key ? state : { data: null, error: null }
}
