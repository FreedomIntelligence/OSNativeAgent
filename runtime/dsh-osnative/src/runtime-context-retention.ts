import { Context, Service } from '@deepseek-ai/cordis'
import { createUserMessage } from '@deepseek-ai/dsh-llm'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import { sessionEvents } from './harness.js'
import './sessions.js'

declare module '@deepseek-ai/dsh-llm' {
  interface MessageSourceMap {
    osnativeContextReceipt: { readonly kind: 'osnative_context_receipt'; readonly originalSeq: number }
  }
}

/** Full runtime snapshots supersede one another; never apply this to deltas or user messages. */
function isSnapshot(event: SessionEvent | undefined): event is SessionEvent & { type: 'user/message' } {
  if (event?.type !== 'user/message') return false
  const source = event.data.source
  return source.kind === 'plugin' && source.plugin === '@deepseek-ai/dsh-system-prompt'
    && source.form === 'snapshot'
}

/** Keep a stable initial prefix and recent full snapshots, offloading older copies in batches. */
export function retainRuntimeContext(session: Session): number {
  const events = sessionEvents(session)
  const snapshots = session.surface.nodes.map(seq => events[seq]).filter(isSnapshot)
  if (snapshots.length <= 5) return 0
  // Preserve the first snapshot for prefix caching and both most recent ones
  // for local continuity. Canonical history remains exactly recoverable.
  const stale = snapshots.slice(1, -2)
  if (stale.reduce((chars, event) => chars + JSON.stringify(event.data.content).length, 0) < 8_000) return 0
  for (const event of stale) {
    session.append('user/message', createUserMessage({
      source: { kind: 'osnative_context_receipt', originalSeq: event.seq },
      content: [{ type: 'text', text: `Superseded runtime snapshot; use the latest runtime context. Historical copy: os_session_read(from_seq=${event.seq}, limit=1, include_internal=true).` }],
    }), { surfaceOp: { op: 'replace', start: event.seq, end: event.seq }, sourceEventSeqs: [event.seq] })
  }
  return stale.length
}

export class RuntimeContextRetentionService extends Service {
  constructor(ctx: Context) {
    super(ctx, 'osRuntimeContextRetention')
    ctx.on('session/event', (session, event) => {
      if (!isSnapshot(event) || !ctx.osSessions.owns(ctx.agents.get(session.id))) return
      queueMicrotask(() => {
        try { retainRuntimeContext(session) }
        catch (error: unknown) { ctx.logger.warn(`Runtime context retention failed: ${error instanceof Error ? error.message : String(error)}`) }
      })
    })
  }
}
