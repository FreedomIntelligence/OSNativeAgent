import { Context, Service } from '@deepseek-ai/cordis'
import type { ImageAttachmentRef } from '@deepseek-ai/dsh-attachment'
import { contentHasImage, freezeMessage, type ContentBlock } from '@deepseek-ai/dsh-llm'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import z from '@deepseek-ai/schemastery'
import { sessionEvents } from './harness.js'
import './link.js'
import './sessions.js'
import '@deepseek-ai/dsh-attachment'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osImageRetention: ImageRetentionService
  }
}

export interface ImageRetentionConfig {
  /** How many recent image-bearing tool results keep their image blocks after an offload. */
  readonly keepRecentImages?: number
  /** Offload only once more than this many image-bearing results are in context. */
  readonly imageOffloadAt?: number
}

export const ImageRetentionConfig: z<ImageRetentionConfig> = z.object({
  keepRecentImages: z.number().step(1).min(0).max(64).default(2),
  imageOffloadAt: z.number().step(1).min(0).max(128).default(5),
})

/**
 * Offloads older screenshots in batches. Images accumulate until more than
 * `imageOffloadAt` image-bearing results are in context; then, in one pass,
 * all but the newest `keepRecentImages` are permanently replaced by a text
 * placeholder naming the attachment. Between offloads the history is not
 * rewritten, so the provider can reuse the request prefix. Replacement uses
 * the replay-safe `surfaceOp: replace`; text blocks are preserved.
 */
export class ImageRetentionService extends Service {
  constructor(ctx: Context, readonly config: ImageRetentionConfig) {
    super(ctx, 'osImageRetention')
    ctx.on('session/event', (session, event) => {
      if (event.type !== 'tool/result') return
      if (!this.ctx.osSessions.owns(this.ctx.agents.get(session.id))) return
      // Defer past the append publication boundary: Session rejects an append
      // reentered while the originating append is still publishing.
      queueMicrotask(() => {
        try {
          this.pruneSession(session)
        } catch (error: unknown) {
          this.ctx.logger.warn(`image retention failed: ${error instanceof Error ? error.message : String(error)}`)
        }
      })
    })
  }

  /**
   * Returns the number of replaced nodes. Idempotent: offloaded results carry
   * no image blocks, so the pass triggered by each replacement event finds at
   * most `keepRecentImages` candidates and does nothing.
   */
  pruneSession(session: Session): number {
    const keep = this.config.keepRecentImages ?? 2
    const offloadAt = Math.max(keep, this.config.imageOffloadAt ?? 5)
    const candidates: { seq: number; event: SessionEvent }[] = []
    const events = sessionEvents(session)
    for (const seq of [...session.surface.nodes]) {
      const event = events[seq]
      if (event?.type !== 'tool/result') continue
      const result = event.data.message.content[0]
      if (result?.type === 'tool-result' && contentHasImage(result.content)) candidates.push({ seq, event })
    }
    if (candidates.length <= offloadAt) return 0
    let pruned = 0
    for (const { seq, event } of candidates.slice(0, Math.max(0, candidates.length - keep))) {
      if (event.type !== 'tool/result') continue
      const result = event.data.message.content[0]
      const content = result.content.map(block => isImageBlock(block)
        ? { type: 'text' as const, text: `[Historical image omitted from context: ${block.attachment.name ?? block.attachment.attachmentId}; attachment_id=${JSON.stringify(block.attachment.attachmentId)}. Use os_recall_images with this attachment_id to view it again. Recall comparison images together; this is not a fresh device observation.]` }
        : block)
      if (contentHasImage(content)) continue
      const message = freezeMessage({
        ...event.data.message,
        content: [{ ...result, content }] as [typeof result],
      })
      session.append('tool/result', {
        ...event.data,
        message,
      }, {
        surfaceOp: { op: 'replace', start: seq, end: seq },
        sourceEventSeqs: [seq],
      })
      pruned += 1
    }
    return pruned
  }

  /** Only references already admitted to this Session can be recalled. */
  recall(session: Session, attachmentIds: readonly string[]): readonly ImageAttachmentRef[] | undefined {
    const found = new Map<string, ImageAttachmentRef>()
    // Read the durable event history, including nodes replaced by pruning.
    // Looking in the attachment store alone would bypass Session ownership.
    for (const event of sessionEvents(session)) {
      if (event.type !== 'tool/result') continue
      for (const result of event.data.message.content) {
        if (result.type !== 'tool-result') continue
        for (const block of result.content) {
          if (isImageBlock(block) && attachmentIds.includes(block.attachment.attachmentId)) {
            found.set(block.attachment.attachmentId, block.attachment)
          }
        }
      }
    }
    if (attachmentIds.some(id => !found.has(id))) return undefined
    return attachmentIds.map(id => found.get(id)!)
  }
}

function isImageBlock(block: ContentBlock): block is ContentBlock & { type: 'image'; attachment: ImageAttachmentRef } {
  return block.type === 'image'
}
