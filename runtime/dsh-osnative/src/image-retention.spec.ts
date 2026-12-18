import { describe, expect, it } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import type { ContentBlock, ToolResultMessage } from '@deepseek-ai/dsh-llm'
import { Session, type SessionEvent, type SessionId } from '@deepseek-ai/dsh-session'
import { ImageRetentionService } from './image-retention.js'

function imageBlock(name: string): ContentBlock {
  return {
    type: 'image',
    attachment: {
      attachmentId: `att-${name}`,
      mediaType: 'image/jpeg',
      bytes: 1024,
      width: 100,
      height: 100,
      name,
    },
  } as unknown as ContentBlock
}

function resultMessage(callId: string, content: ContentBlock[]): ToolResultMessage {
  return {
    id: `msg-${callId}`,
    role: 'user',
    content: [{ type: 'tool-result', toolCallId: callId, content }],
    source: { kind: 'tool', callId },
  } as unknown as ToolResultMessage
}

function appendResult(session: Session, callId: string, content: ContentBlock[]): SessionEvent {
  return session.append('tool/result', {
    turn: 1,
    step: 1,
    message: resultMessage(callId, content),
  }, { surfaceOp: 'append' })
}

function surfaceResults(session: Session): ToolResultMessage[] {
  const messages: ToolResultMessage[] = []
  for (const seq of [...session.surface.nodes]) {
    const event = session.events[seq]
    if (event?.type === 'tool/result') messages.push(event.data.message)
  }
  return messages
}

function blockTypes(message: ToolResultMessage): string[] {
  return message.content[0]!.content.map(block => block.type)
}

function createService(keepRecentImages = 2, imageOffloadAt = keepRecentImages): ImageRetentionService {
  return new ImageRetentionService(new Context(), { keepRecentImages, imageOffloadAt })
}

describe('image retention', () => {
  it('leaves history unchanged until the batch is full, then offloads to the newest few at once', () => {
    const session = Session.create('session-batch' as SessionId)
    const service = createService(3, 8)
    for (let index = 1; index <= 8; index += 1) {
      appendResult(session, `call-${index}`, [imageBlock(`${index}.jpg`)])
      expect(service.pruneSession(session)).toBe(0)
    }
    appendResult(session, 'call-9', [imageBlock('9.jpg')])
    expect(service.pruneSession(session)).toBe(6)
    const images = surfaceResults(session).map(message => blockTypes(message)[0])
    expect(images).toEqual(['text', 'text', 'text', 'text', 'text', 'text', 'image', 'image', 'image'])
    // The next images accumulate again without rewriting the offloaded prefix.
    appendResult(session, 'call-10', [imageBlock('10.jpg')])
    expect(service.pruneSession(session)).toBe(0)
  })

  it('prunes images older than the newest keepRecentImages results and keeps text blocks', () => {
    const session = Session.create('session-1' as SessionId)
    appendResult(session, 'call-1', [{ type: 'text', text: 'first' }, imageBlock('one.jpg')])
    appendResult(session, 'call-2', [{ type: 'text', text: 'second' }, imageBlock('two.jpg')])
    appendResult(session, 'call-3', [{ type: 'text', text: 'third' }, imageBlock('three.jpg')])
    appendResult(session, 'call-4', [{ type: 'text', text: 'fourth' }, imageBlock('four.jpg')])

    const pruned = createService(2).pruneSession(session)
    expect(pruned).toBe(2)

    const results = surfaceResults(session)
    expect(results).toHaveLength(4)
    expect(blockTypes(results[0]!)).toEqual(['text', 'text'])
    expect(results[0]!.content[0]!.content[1]).toMatchObject({ type: 'text', text: expect.stringContaining('attachment_id="att-one.jpg"') })
    expect(results[1]!.content[0]!.content[1]).toMatchObject({ type: 'text', text: expect.stringContaining('os_recall_images') })
    // Text blocks survive every rewrite.
    expect(results[0]!.content[0]!.content[0]).toEqual({ type: 'text', text: 'first' })
    // The two most recent image results are untouched.
    expect(blockTypes(results[2]!)).toEqual(['text', 'image'])
    expect(blockTypes(results[3]!)).toEqual(['text', 'image'])
  })

  it('never touches text-only results and is idempotent', () => {
    const session = Session.create('session-2' as SessionId)
    appendResult(session, 'call-1', [{ type: 'text', text: 'plain text result' }])
    appendResult(session, 'call-2', [imageBlock('one.jpg')])
    appendResult(session, 'call-3', [imageBlock('two.jpg')])

    const service = createService(2)
    expect(service.pruneSession(session)).toBe(0)
    const results = surfaceResults(session)
    expect(results[0]!.content[0]!.content[0]).toEqual({ type: 'text', text: 'plain text result' })
    // A second pass is a no-op.
    expect(service.pruneSession(session)).toBe(0)
  })

  it('keeps replay linkage: replacements cite the shadowed node', () => {
    const session = Session.create('session-3' as SessionId)
    const first = appendResult(session, 'call-1', [imageBlock('one.jpg')])
    appendResult(session, 'call-2', [imageBlock('two.jpg')])

    expect(createService(1).pruneSession(session)).toBe(1)
    const replacement = session.events[session.events.length - 1]!
    expect(replacement.type).toBe('tool/result')
    expect(replacement.sourceEventSeqs).toEqual([first.seq])
    expect(session.surface.nodes).not.toContain(first.seq)
    expect(session.events[first.seq]!.type).toBe('tool/result')
  })

  it('recalls exact historical images as a group after pruning, in requested order', () => {
    const session = Session.create('comparison' as SessionId)
    const service = createService(1)
    appendResult(session, 'before', [imageBlock('wall-before.jpg')])
    appendResult(session, 'other', [imageBlock('desk-before.jpg')])
    appendResult(session, 'after', [imageBlock('wall-after.jpg')])
    expect(service.pruneSession(session)).toBe(2)
    const refs = service.recall(session, ['att-wall-before.jpg', 'att-wall-after.jpg'])
    expect(refs?.map(ref => ref.name)).toEqual(['wall-before.jpg', 'wall-after.jpg'])
    appendResult(session, 'recall', refs!.map(attachment => ({ type: 'image', attachment })))
    service.pruneSession(session)
    const images = surfaceResults(session).flatMap(message => message.content[0]!.content).filter(block => block.type === 'image')
    expect(images.map(block => block.attachment.name)).toEqual(['wall-before.jpg', 'wall-after.jpg'])
    expect(service.recall(session, ['att-wall-before.jpg', 'unobserved'])).toBeUndefined()
    expect(service.recall(Session.create('another' as SessionId), ['att-wall-before.jpg'])).toBeUndefined()
  })
})
