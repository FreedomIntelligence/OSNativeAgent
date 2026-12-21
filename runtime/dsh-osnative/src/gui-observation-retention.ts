import { Context, Service } from '@deepseek-ai/cordis'
import { freezeMessage, type ContentBlock } from '@deepseek-ai/dsh-llm'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import type { JsonObject } from './wire.js'
import './sessions.js'

export interface GuiObservationRetentionConfig {
  /** Recent distinct GUI trees kept after an offload; the latest is always complete. */
  readonly keepRecentTrees?: number
  /** Offload only once more than this many complete trees are in context. */
  readonly treeOffloadAt?: number
}

interface Observation {
  readonly value: JsonObject
  readonly tree: JsonObject
  readonly recovery: boolean
  readonly blockIndex: number
}

/**
 * Bound GUI history without slicing JSON, changing receipts, or hiding current
 * controls. Trees accumulate until more than `treeOffloadAt` are complete in
 * context, then all but the newest distinct `keepRecentTrees` are reduced to
 * receipts in one pass, so the history between offloads stays unchanged.
 */
export class GuiObservationRetentionService extends Service {
  constructor(ctx: Context, readonly config: GuiObservationRetentionConfig = {}) {
    super(ctx, 'osGuiObservationRetention')
    ctx.on('session/event', (session, event) => {
      if (event.type !== 'tool/result' || !ctx.osSessions.owns(ctx.agents.get(session.id))) return
      queueMicrotask(() => {
        try {
          this.pruneSession(session)
        } catch (error: unknown) {
          ctx.logger.warn(`GUI history retention failed: ${error instanceof Error ? error.message : String(error)}`)
        }
      })
    })
  }

  pruneSession(session: Session): number {
    const candidates: { seq: number; event: SessionEvent & { type: 'tool/result' }; observation: Observation }[] = []
    for (const seq of [...session.surface.nodes]) {
      const event = session.events[seq]
      if (event?.type !== 'tool/result') continue
      const observation = readObservation(event.data.message.content[0].content)
      if (observation) candidates.push({ seq, event, observation })
    }
    const keep = Math.max(1, this.config.keepRecentTrees ?? 2)
    if (candidates.length <= (this.config.treeOffloadAt ?? 5)) return 0
    const seen = new Set<string>()
    let retained = 0
    let pruned = 0
    for (const { seq, event, observation } of candidates.reverse()) {
      const identity = typeof observation.tree.tree_id === 'string' ? observation.tree.tree_id : `event:${seq}`
      if (retained < keep && !seen.has(identity)) {
        seen.add(identity)
        retained += 1
        continue
      }
      const historical: JsonObject = { ...observation.tree,
        tree_context_omitted: true,
        tree_source_event_seq: seq,
        tree_context_instruction: 'Historical GUI tree omitted. Use gui_observe for current controls; this receipt is not a fresh observation.',
      }
      delete historical.nodes
      delete historical.ui_tree
      const value: JsonObject = observation.recovery
        ? { ...observation.value, data: {
          ...(observation.value.data as JsonObject), recovery_observation: {
            ...((observation.value.data as JsonObject).recovery_observation as JsonObject), data: historical,
          },
        } }
        : { ...observation.value, data: historical }
      const result = event.data.message.content[0]
      const content = result.content.map((block, index) => index === observation.blockIndex
        ? { type: 'text' as const, text: JSON.stringify(value) } : block)
      session.append('tool/result', { ...event.data, message: freezeMessage({
        ...event.data.message, content: [{ ...result, content }] as [typeof result],
      }) }, { surfaceOp: { op: 'replace', start: seq, end: seq }, sourceEventSeqs: [seq] })
      pruned += 1
    }
    return pruned
  }
}

function readObservation(blocks: readonly ContentBlock[]): Observation | undefined {
  for (const [blockIndex, block] of blocks.entries()) {
    if (block.type !== 'text') continue
    let value: unknown
    try { value = JSON.parse(block.text) } catch { continue }
    if (!isObject(value) || !isObject(value.data)) continue
    const recovery = isObject(value.data.recovery_observation) && isObject(value.data.recovery_observation.data)
    const tree = recovery ? (value.data.recovery_observation as JsonObject).data : value.data
    if (isObject(tree) && (Array.isArray(tree.nodes) || typeof tree.ui_tree === 'string') && typeof tree.package === 'string'
      && tree.content_trust === 'untrusted_app_observation') {
      return { value, tree, recovery, blockIndex }
    }
  }
  return undefined
}

function isObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}
