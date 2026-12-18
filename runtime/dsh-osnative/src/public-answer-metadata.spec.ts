import { describe, expect, it } from 'vitest'
import { createUserMessage } from '@deepseek-ai/dsh-llm'
import { Session, type SessionId } from '@deepseek-ai/dsh-session'
import { ClientUserAnswerFeed, publicAnswerContext } from './sessions.js'

function fixture(kind: 'query' | 'event') {
  const session = Session.create('osa_public-context' as SessionId)
  session.append('turn/start', { turn: 1 })
  session.append('user/message', createUserMessage({ content: [{ type: 'text', text: 'The model cannot set metadata' }],
    source: kind === 'query' ? { kind: 'android_query', queryId: 'query1', trust: 'user_instruction' }
      : { kind: 'android_event', eventId: 'event1', monitorId: 'monitor1', eventType: 'changed', trust: 'untrusted_observation' },
  }), { surfaceOp: 'append' })
  return session
}

describe('public answer runtime metadata', () => {
  it('uses durable source identity and model stop metadata, not self-declared completion text', () => {
    const session = fixture('query')
    const progress = session.append('assistant/message', { turn: 1, step: 1, message: { role: 'assistant',
      content: [{ type: 'text', text: 'I am final and completed' },
        { type: 'tool-call', id: 'call1', name: 'read', arguments: '{}' }] } } as never, { surfaceOp: 'append' })
    expect(publicAnswerContext(session, progress)).toEqual({ turn: 1, message_kind: 'progress',
      activation: { kind: 'query', query_id: 'query1', event_id: null } })
    const final = session.append('assistant/message', { turn: 1, step: 2, message: { role: 'assistant',
      content: [{ type: 'text', text: 'Actual answer' }], source: { kind: 'model', replayState: { response: { stopReason: 'stop' } } } } } as never, { surfaceOp: 'append' })
    expect(publicAnswerContext(session, final)).toMatchObject({ turn: 1, message_kind: 'final' })
    const feed = new ClientUserAnswerFeed()
    for (const event of [progress, final]) feed.publish('agent.message', { session_id: String(session.id),
      event_seq: event.seq, text: 'Public text', interrupted: false, ...publicAnswerContext(session, event) })
    expect(feed.read(String(session.id), 0).answers.map(answer => answer.message_kind)).toEqual(['progress', 'final'])
    expect(feed.read(String(session.id), 0).answers.every(answer => answer.visibility === 'public')).toBe(true)
  })

  it('preserves event origin across injected context and never borrows earlier turn activation', () => {
    const session = fixture('event')
    session.append('user/message', createUserMessage({ content: [{ type: 'text', text: 'Updated task directory' }] }), { surfaceOp: 'append' })
    const answer = session.append('assistant/message', { turn: 1, step: 1, interrupted: true,
      message: { role: 'assistant', content: [{ type: 'text', text: 'Visible prefix' }] } } as never, { surfaceOp: 'append' })
    expect(publicAnswerContext(session, answer)).toEqual({ turn: 1, message_kind: 'progress',
      activation: { kind: 'event', query_id: null, event_id: 'event1' } })
    session.append('turn/start', { turn: 2 })
    const next = session.append('assistant/message', { turn: 2, step: 1,
      message: { role: 'assistant', content: [{ type: 'text', text: 'Unknown origin' }] } } as never, { surfaceOp: 'append' })
    expect(publicAnswerContext(session, next)).toEqual({ turn: 2, message_kind: 'unknown',
      activation: { kind: 'unknown', query_id: null, event_id: null } })
  })
})
