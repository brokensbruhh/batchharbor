import { ForbiddenError, SignedOutError } from './api'
import type { Live } from './live'

export function LoadError({ error, live }: { error: Error | null; live: Live }) {
  if (!error || live.error) {
    return null
  }
  if (error instanceof SignedOutError) {
    return (
      <p className="problem" role="alert">
        You are signed out. <button onClick={() => location.reload()}>Sign in</button>
      </p>
    )
  }
  return (
    <p className="problem" role="alert">
      {error.message}
      {!(error instanceof ForbiddenError) && '. Trying again.'}
    </p>
  )
}
