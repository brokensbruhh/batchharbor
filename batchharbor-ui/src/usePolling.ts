import { useEffect, useRef, useState } from 'react'
import { ForbiddenError, SignedOutError } from './api'
import { retryDelay } from './retry'

export interface Polled<T> {
  data: T | null
  error: Error | null
}

/**
 * Polls while the tab is visible and keeps the last value if a request fails. After a failure it
 * tries again in 5 seconds, then less and less often.
 * Stops on 401/403 until the tab becomes visible again.
 *
 * @param key reloads when it changes, or stops polling when null
 * @param version reloads when it changes without clearing the previous data
 * @param load fetches data for the current key
 * @param interval delay in ms, or a function of the latest response
 */
export function usePolling<T>(
  key: string | null,
  version: number,
  load: (signal: AbortSignal) => Promise<T>,
  interval: number | ((data: T) => number) = 30_000,
): Polled<T> {
  const [state, setState] = useState<Polled<T> & { key: string | null }>({ key, data: null, error: null })
  const latest = useRef({ load, interval })

  useEffect(() => {
    latest.current = { load, interval }
  })

  useEffect(() => {
    if (key === null) {
      setState((old) => (old.key === null && old.data === null && old.error === null ? old : { key: null, data: null, error: null }))
      return
    }
    let disposed = false
    let current: AbortController | null = null
    let seq = 0
    let timer: ReturnType<typeof setTimeout> | undefined
    let failures = 0

    async function tick() {
      clearTimeout(timer)
      current?.abort()
      current = null
      if (document.hidden) {
        return
      }
      const req = new AbortController()
      current = req
      const id = ++seq
      let pause: number
      try {
        const data = await latest.current.load(req.signal)
        if (disposed || id !== seq || req.signal.aborted) {
          return
        }
        failures = 0
        setState({ key, data, error: null })
        const next = latest.current.interval
        pause = typeof next === 'number' ? next : next(data)
      } catch (error) {
        if (disposed || id !== seq || req.signal.aborted) {
          return
        }
        setState((old) => ({ key, data: old.key === key ? old.data : null, error: error as Error }))
        if (error instanceof SignedOutError || error instanceof ForbiddenError) {
          return
        }
        pause = retryDelay(++failures)
      }
      if (!disposed && id === seq && !req.signal.aborted) {
        timer = setTimeout(tick, pause)
      }
    }

    function onVisibilityChange() {
      failures = 0
      void tick()
    }

    void tick()
    document.addEventListener('visibilitychange', onVisibilityChange)
    return () => {
      disposed = true
      current?.abort()
      current = null
      clearTimeout(timer)
      document.removeEventListener('visibilitychange', onVisibilityChange)
    }
  }, [key, version])

  return state.key === key ? state : { data: null, error: null }
}
