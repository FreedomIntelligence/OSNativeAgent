import { describe, expect, it } from 'vitest'
import { createUserMessage } from '@deepseek-ai/dsh-llm'
import { Session, type SessionId } from '@deepseek-ai/dsh-session'
import { readSessionHistory } from './task-context.js'
import { retainRuntimeContext } from './runtime-context-retention.js'

function fixture(size = 3000) {
  const session = Session.create('osa_retention' as SessionId)
  const user = session.append('user/message', createUserMessage({ content: [{ type: 'text', text: 'Keep this original instruction.' }],
    source: { kind: 'android_query', queryId: 'original', trust: 'user_instruction' } }), { surfaceOp: 'append' })
  const snapshots = Array.from({ length: 6 }, (_, index) => session.append('user/message', createUserMessage({
    content: [{ type: 'text', text: `Runtime snapshot ${index}: ` + 'x'.repeat(size) }],
    source: { kind: 'plugin', plugin: '@deepseek-ai/dsh-system-prompt', form: 'snapshot' },
  }), { surfaceOp: 'append' }))
  return { session, user, snapshots }
}

describe('superseded runtime-context retention', () => {
  it('keeps the initial prefix and latest two snapshots, with exact journal recovery', () => {
    const { session, user, snapshots } = fixture()
    expect(retainRuntimeContext(session)).toBe(3)
    for (const event of [user, snapshots[0]!, ...snapshots.slice(-2)]) expect(session.surface.nodes).toContain(event.seq)
    for (const event of snapshots.slice(1, -2)) {
      expect(session.surface.nodes).not.toContain(event.seq)
      expect(session.events[event.seq]).toEqual(event)
      const page = readSessionHistory(session, { from_seq: event.seq, limit: 1, include_internal: true })
      expect(page.records).toMatchObject([{ seq: event.seq, text: JSON.stringify(event), truncated: false }])
    }
    expect(retainRuntimeContext(session)).toBe(0)
  })

  it('ignores tiny savings, deltas, other plugins and text impersonating a snapshot', () => {
    const { session } = fixture(100)
    for (const source of [
      { kind: 'plugin', plugin: '@deepseek-ai/dsh-system-prompt', form: 'delta' },
      { kind: 'plugin', plugin: 'some-other-plugin', form: 'snapshot' },
    ] as const) session.append('user/message', createUserMessage({ source,
      content: [{ type: 'text', text: 'Current runtime context. ' + 'x'.repeat(10000) }] }), { surfaceOp: 'append' })
    const before = [...session.surface.nodes]
    expect(retainRuntimeContext(session)).toBe(0)
    expect(session.surface.nodes).toEqual(before)
  })
})
