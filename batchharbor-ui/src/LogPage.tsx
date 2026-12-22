import { useEffect } from 'react'
import { ActionTable } from './ActionTable'
import { get, type ActionList } from './api'
import { LoadError } from './LoadError'
import type { Live } from './live'
import { LOG, logHash } from './route'
import { usePolling } from './usePolling'

export function LogPage({ cursor, live, now }: { cursor: number | null; live: Live; now: number }) {
  const { data, error } = usePolling(logHash(cursor), live.version, (signal) =>
    get<ActionList>('audit?size=50' + (cursor ? '&cursor=' + cursor : ''), signal),
  )
  useEffect(() => {
    document.title = 'Action log – BatchHarbor'
  }, [])
  return (
    <>
      <LoadError error={error} live={live} />
      {data && data.items.length > 0 && <ActionTable caption="Action log" list={data} now={now} showRun />}
      {data && data.items.length === 0 && (
        <div className="empty">
          <h2>Nobody has done anything yet</h2>
          <p>Every stop, restart, recover and abandon made in BatchHarbor is written down here.</p>
        </div>
      )}
      {data && (cursor || data.nextCursor) && (
        <nav aria-label="Pages">
          {cursor && <a href={LOG}>Back to newest</a>}
          {data.nextCursor && <a href={logHash(data.nextCursor)}>Show earlier</a>}
        </nav>
      )}
    </>
  )
}
