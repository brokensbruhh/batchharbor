import { useEffect, useState } from 'react'

export type Route = { page: 'list' } | { page: 'run'; id: number } | { page: 'log'; cursor: number | null }

export const LOG = '#/log'

export const runHash = (id: number) => '#/run/' + id

export const logHash = (cursor: number | null) => LOG + (cursor ? '?before=' + cursor : '')

export function parseRoute(hash: string): Route {
  const [path, query] = hash.split('?', 2) as [string, string | undefined]
  const run = /^#\/run\/([1-9]\d{0,14})$/.exec(path)
  if (run) {
    return { page: 'run', id: Number(run[1]) }
  }
  return path === LOG ? { page: 'log', cursor: parseId(new URLSearchParams(query).get('before')) } : { page: 'list' }
}

export function parseId(value: string | null): number | null {
  const id = Number(value)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

export function useHash(): string {
  const [hash, setHash] = useState(location.hash)
  useEffect(() => {
    const onHashChange = () => setHash(location.hash)
    addEventListener('hashchange', onHashChange)
    return () => removeEventListener('hashchange', onHashChange)
  }, [])
  return hash
}
