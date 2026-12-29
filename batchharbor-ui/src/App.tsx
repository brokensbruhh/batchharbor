import { useEffect, useRef } from 'react'
import { ForbiddenError, get, SignedOutError, type Session } from './api'
import { formatZone } from './format'
import { ListPage } from './ListPage'
import { useLive, useTicking, type Live } from './live'
import { LogPage } from './LogPage'
import { LOG, parseRoute, useHash, type Route } from './route'
import { RunPage } from './RunPage'
import { usePolling } from './usePolling'

export function App() {
  const hash = useHash()
  const route = parseRoute(hash)
  const session = usePolling('session', 0, (signal) => get<Session>('session', signal), 300_000)
  const live = useLive()
  const clock = useTicking()
  // Changing the filters does not lead to another page.
  const place = route.page === 'list' ? 'list' : hash
  useEffect(() => {
    // The browser keeps the position for Back, but a page that has just been opened starts at its top.
    if (route.page !== 'list') {
      document.documentElement.scrollTop = 0
    }
  }, [place, route.page])
  const main = useRef<HTMLElement>(null)
  const lastPlace = useRef(place)
  useEffect(() => {
    // The clicked link is gone with its page. Without the focus a screen reader would say nothing.
    if (lastPlace.current !== place) {
      lastPlace.current = place
      main.current!.focus({ preventScroll: true })
    }
  }, [place])
  return (
    <>
      <header>
        <h1>
          <a href="#/">BatchHarbor</a>
        </h1>
        <nav aria-label="Sections">
          <a href="#/" aria-current={route.page === 'list' ? 'page' : undefined}>
            Executions
          </a>
          <a href={LOG} aria-current={route.page === 'log' ? 'page' : undefined}>
            Action log
          </a>
        </nav>
        {session.data?.user && <span className="user">{session.data.user}</span>}
        <Connection error={live.error} loaded={live.dashboard !== null} />
      </header>
      <main ref={main} tabIndex={-1} aria-label={nameOf(route)}>
        {live.error instanceof ForbiddenError ? (
          <div className="empty" role="alert">
            <h2>You cannot view this console</h2>
            <p>{live.error.message}. Ask the administrator of this application for access.</p>
          </div>
        ) : (
          <Page route={route} live={live} now={clock + live.clockOffset} denial={session.data?.denial ?? null} />
        )}
      </main>
      <footer>Times are in your time zone, {formatZone(clock)}</footer>
    </>
  )
}

function nameOf(route: Route): string {
  switch (route.page) {
    case 'run':
      return 'Run ' + route.id
    case 'log':
      return 'Action log'
    case 'list':
      return 'Executions'
  }
}

function Page({ route, live, now, denial }: { route: Route; live: Live; now: number; denial: string | null }) {
  switch (route.page) {
    case 'run':
      return <RunPage key={route.id} id={route.id} live={live} now={now} denial={denial} />
    case 'log':
      return <LogPage cursor={route.cursor} live={live} now={now} />
    case 'list':
      return <ListPage live={live} now={now} />
  }
}

function Connection({ error, loaded }: { error: Error | null; loaded: boolean }) {
  if (error instanceof SignedOutError) {
    return (
      <p className="connection is-lost" role="alert">
        You are signed out. <button onClick={() => location.reload()}>Sign in</button>
      </p>
    )
  }
  if (error instanceof ForbiddenError) {
    return null
  }
  if (error) {
    return (
      <p className="connection is-lost" role="alert">
        {loaded ? 'No new data, trying again. ' : 'Cannot load data, trying again. '}
        {error.message}
      </p>
    )
  }
  return <p className="connection">{loaded ? 'Live' : 'Loading'}</p>
}
