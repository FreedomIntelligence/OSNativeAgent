import type { Context } from '@deepseek-ai/cordis'
import { isAgentLoopRequest, type GenerateOptions, type StreamChunk } from '@deepseek-ai/dsh-llm'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { EVENT_SILENT_COMPLETION } from './sessions.js'
import { sessionEvents } from './harness.js'
import './sessions.js'

/**
 * In an event-wakeup turn a model may end with a completed `stop` and nothing
 * to say: the event did not need the user. The adapter reports that as
 * EMPTY_RESPONSE and the loop would retry it, keeping the device turn open and
 * blocking every other Session. There it becomes the internal silent
 * completion. A turn that carries a user request keeps the ordinary retry, so
 * an empty response never drops the request.
 */
export function quietCompletion(chunks: AsyncIterable<StreamChunk>): AsyncIterable<StreamChunk> {
  return (async function* () {
    let content = false
    let lastIndex = -1
    for await (const chunk of chunks) {
      if (chunk.type === 'block-start') {
        lastIndex = Math.max(lastIndex, chunk.index)
        content ||= chunk.blockType !== 'reasoning'
      }
      const silent = chunk.type === 'finish' && chunk.reason.kind === 'error' && !content
        && chunk.reason.failure.code === 'EMPTY_RESPONSE'
        && (chunk.replayState?.response as { stopReason?: unknown } | undefined)?.stopReason === 'stop'
      if (!silent) {
        yield chunk
        continue
      }
      const index = lastIndex + 1
      const blocks = Array.isArray(chunk.replayState?.blocks) ? chunk.replayState.blocks : []
      yield { type: 'block-start', index, blockType: 'text' }
      yield { type: 'text-delta', index, text: EVENT_SILENT_COMPLETION }
      yield { type: 'block-end', index, block: { type: 'text', text: EVENT_SILENT_COMPLETION } }
      yield {
        type: 'finish', reason: { kind: 'stop' },
        ...(chunk.replayState ? { replayState: { ...chunk.replayState, blocks: [...blocks, { type: 'text' }] } } : {}),
      } as StreamChunk
    }
  })()
}

/** Whether the current turn was started by an Android event rather than a user request. */
export function eventWakeupTurn(events: readonly SessionEvent[]): boolean {
  const start = events.findLastIndex(event => event.type === 'turn/start')
  if (start < 0) return false
  let event = false
  for (const item of events.slice(start)) {
    if (item.type !== 'user/message') continue
    const kind = (item.data as { source?: { kind?: unknown } }).source?.kind
    if (kind === 'android_query') return false
    if (kind === 'android_event') event = true
  }
  return event
}

export function installQuietCompletion(ctx: Context): void {
  ctx.on('llm/stream', (options: GenerateOptions, next: () => AsyncIterable<StreamChunk>) => {
    if (!isAgentLoopRequest(options) || options.sessionId === undefined) return next()
    const agent = ctx.agents.get(options.sessionId)
    if (!agent || !ctx.osSessions.owns(agent)) return next()
    if (!eventWakeupTurn(sessionEvents(agent.session))) return next()
    return quietCompletion(next())
  })
}
