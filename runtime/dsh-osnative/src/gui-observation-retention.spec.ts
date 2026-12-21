import { describe, expect, it } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import type { ContentBlock, ToolResultMessage } from '@deepseek-ai/dsh-llm'
import { Session, type SessionId } from '@deepseek-ai/dsh-session'
import { GuiObservationRetentionService } from './gui-observation-retention.js'
import { deriveSessionMetrics } from './trajectory.js'
import { modelFacingResult } from './invoker.js'

function tree(identity: string) {
  return { package: 'qq', tree_id: identity, observed_at: identity, node_count: 56, truncated: false,
    content_trust: 'untrusted_app_observation',
    nodes: Array.from({ length: 56 }, (_, index) => ({ node_handle: `node_${index}`, clickable: true,
      text: index === 40 ? '消息' : index === 41 ? '群聊' : '公告内容'.repeat(50), bounds: [0, index * 10, 100, index * 10 + 10] })),
  }
}

function append(session: Session, callId: string, value: unknown, blocks: ContentBlock[] = []) {
  const message = { id: `msg-${callId}`, role: 'user', source: { kind: 'tool', callId },
    content: [{ type: 'tool-result', toolCallId: callId, content: [{ type: 'text', text: JSON.stringify(value) }, ...blocks] }],
  } as unknown as ToolResultMessage
  return session.append('tool/result', { turn: 1, step: 1, message }, { surfaceOp: 'append' })
}

function values(session: Session): any[] {
  return session.surface.nodes.map(seq => {
    const event = session.events[seq]!
    if (event.type !== 'tool/result') throw new Error('expected result')
    const block = event.data.message.content[0].content[0]!
    if (block.type !== 'text') throw new Error('expected JSON')
    return JSON.parse(block.text)
  })
}

function service(keepRecentTrees = 3, treeOffloadAt = keepRecentTrees) {
  return new GuiObservationRetentionService(new Context(), { keepRecentTrees, treeOffloadAt })
}

describe('GUI observation context retention', () => {
  it('offloads compact ui_tree observations the same way as node arrays', () => {
    const session = Session.create('compact' as SessionId)
    const retention = service(2, 3)
    for (let index = 1; index <= 4; index += 1) {
      append(session, `c${index}`, modelFacingResult({ status: 'success', data: tree(`c${index}`) }))
    }
    expect(retention.pruneSession(session)).toBe(2)
    const kept = values(session)
    expect(kept.map(value => value.data.tree_context_omitted === true)).toEqual([true, true, false, false])
    expect(kept[0].data.ui_tree).toBeUndefined()
    expect(kept[3].data.ui_tree).toContain('node_40 node [click] "消息"')
  })

  it('reduces trees only once the batch is full', () => {
    const session = Session.create('batch' as SessionId)
    const retention = service(3, 8)
    for (let index = 1; index <= 8; index += 1) {
      append(session, `t${index}`, { status: 'success', data: tree(`t${index}`) })
      expect(retention.pruneSession(session)).toBe(0)
    }
    append(session, 't9', { status: 'success', data: tree('t9') })
    expect(retention.pruneSession(session)).toBe(6)
    expect(values(session).map(value => value.data.tree_context_omitted === true))
      .toEqual([true, true, true, true, true, true, false, false, false])
  })

  it('keeps a large latest recovery tree and its clickable controls intact', () => {
    const session = Session.create('recovery' as SessionId)
    const older = append(session, 'older', { status: 'success', data: tree('old') })
    const recovery = { status: 'stale_observation', error: { code: 'STALE_UI', retryable: false }, data: {
      recovery_instruction: 'Choose fresh handles; the failed action was not replayed.',
      recovery_observation: { status: 'success', data: tree('new') },
    } }
    expect(JSON.stringify(recovery).length).toBeGreaterThan(8192)
    append(session, 'recovery', recovery)
    expect(service(1).pruneSession(session)).toBe(1)
    const current = values(session)
    expect(current[1]).toEqual(recovery)
    expect(current[1].data.recovery_observation.data.nodes[40].text).toBe('消息')
    expect(current[1].data.recovery_observation.data.nodes[41].text).toBe('群聊')
    expect(current[0].data.tree_context_omitted).toBe(true)
    expect(current[0].data.nodes).toBeUndefined()
    expect(session.events[older.seq]).toEqual(older)
    expect(session.events.at(-1)?.sourceEventSeqs).toEqual([older.seq])
    const metrics = deriveSessionMetrics(session.events)
    expect(metrics.tool_results).toBe(2)
    expect(metrics.successful_tool_results).toBe(1)
    expect(metrics.unsuccessful_tool_results).toBe(1)
  })

  it('removes duplicate history while preserving a self-contained latest observation', () => {
    const session = Session.create('unchanged' as SessionId)
    append(session, 'first', { status: 'success', data: tree('same') })
    append(session, 'second', { status: 'success', data: { ...tree('same'), observed_at: 'later', tree_unchanged: true } })
    const retention = service(3, 1)
    expect(retention.pruneSession(session)).toBe(1)
    expect(values(session)[1].data.nodes).toHaveLength(56)
    expect(values(session)[1].data.tree_unchanged).toBe(true)
    expect(retention.pruneSession(session)).toBe(0)
  })

  it('keeps distinct changing banners as separate recent trees', () => {
    const session = Session.create('banners' as SessionId)
    for (let index = 0; index < 4; index++) append(session, `call-${index}`, { status: 'success', data: tree(`banner-${index}`) })
    expect(service(3).pruneSession(session)).toBe(1)
    expect(values(session).map(value => value.data.nodes?.length)).toEqual([undefined, 56, 56, 56])
  })

  it('preserves action receipts, recovery errors, other fields and image attachments', () => {
    const session = Session.create('receipts' as SessionId)
    const image = { type: 'image', attachment: { attachmentId: 'capture', mediaType: 'image/jpeg', bytes: 1, width: 1, height: 1 } } as ContentBlock
    const failure = { status: 'stale_observation', error: { code: 'STALE_UI', message: 'missing', retryable: false },
      data: { recovery_instruction: 'Do not replay.', recovery_observation: { status: 'success', data: tree('old') } } }
    append(session, 'old', failure, [image])
    append(session, 'current', { status: 'success', data: { ...tree('current'), performed: true, action: 'click' } })
    service(1).pruneSession(session)
    expect(values(session)[0].error).toEqual(failure.error)
    expect(values(session)[0].data.recovery_instruction).toBe('Do not replay.')
    expect(values(session)[0].data.recovery_observation.status).toBe('success')
    expect(values(session)[1].data).toMatchObject({ performed: true, action: 'click' })
    const historical = session.events[session.surface.nodes[0]!]!
    if (historical.type !== 'tool/result') throw new Error('expected result')
    expect(historical.data.message.content[0].content[1]).toEqual(image)
  })

  it('does not trim unrelated native results or share retention between Sessions', () => {
    const session = Session.create('native' as SessionId)
    const native = { status: 'success', data: { package: 'qq', nodes: ['native API data'], description: 'x'.repeat(20_000) } }
    append(session, 'native', native)
    append(session, 'one', { status: 'success', data: tree('one') })
    const other = Session.create('other' as SessionId)
    append(other, 'other', { status: 'success', data: tree('two') })
    const retention = service(1)
    expect(retention.pruneSession(session)).toBe(0)
    expect(retention.pruneSession(other)).toBe(0)
    expect(values(session)[0]).toEqual(native)
  })
})
