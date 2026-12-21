import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { describe, expect, it } from 'vitest'
import { eventWaitLoop } from './event-wait-guard.js'

function cycle(events: unknown[], count: number, value: unknown = { state: 'pending' }) {
  const add = (name: string, args: unknown, data: unknown) => {
    const id = `${name}-${events.length}`
    events.push({ type: 'tool/call', data: { name, callId: id, arguments: JSON.stringify(args) } },
      { type: 'tool/result', data: { message: { content: [{ type: 'tool-result', toolCallId: id,
        content: [{ type: 'text', text: JSON.stringify({ status: 'success', audit_id: String(events.length), data }) }] }] } } })
  }
  for (let i = 0; i < count; i++) {
    add('read_entity', { entity: 'object-A' }, value)
    add('system_context_get', {}, { time: i })
    add('os_monitor_register', { source: 'time', filter: { deadline_at: i + 10_000 } }, { monitor_id: `mon-${events.length}` })
    add('os_task_update', { summary: `waiting-${i}` }, { revision: i })
  }
  return events
}
const start = () => [{ type: 'turn/start', data: { turn: 1 } }]
const inspect = (events: unknown[]) => eventWaitLoop(events as SessionEvent[], 1, name => name === 'read_entity')

describe('future-wait loop detection', () => {
  it('warns on interleaved unchanged reads and moving deadlines across tools', () => {
    const events = cycle(start(), 4)
    expect(inspect(events)).toEqual({ kind: 'warn', tool: 'read_entity', reads: 4 })
  })
  it('does not terminate or repeatedly remind a continuing cycle after its reminder', () => {
    const events = cycle(start(), 4)
    events.push({ type: 'user/message', data: { source: { kind: 'android_event_wait_guard' } } })
    cycle(events, 40)
    expect(inspect(events)).toBeUndefined()
  })
  it('does not confuse queued next-turn events with consumed external input', () => {
    const events = cycle(start(), 3)
    events.push({ type: 'agent/inbox/spliced', data: { target: 'next-turn', inserted: [{ source: { kind: 'android_event' } }] } })
    cycle(events, 1)
    expect(inspect(events)?.kind).toBe('warn')
    events.push({ type: 'user/message', data: { source: { kind: 'android_event' } } })
    cycle(events, 1)
    expect(inspect(events)).toBeUndefined()
  })
  it('resets when business data changes or a fresh user instruction is consumed', () => {
    const events = cycle(start(), 3)
    cycle(events, 1, { state: 'ready', revision: 2 })
    expect(inspect(events)).toBeUndefined()
    events.push({ type: 'user/message', data: { source: { kind: 'android_query' } } })
    cycle(events, 3)
    expect(inspect(events)).toBeUndefined()
  })
  it('does not infer a wait cycle from reads without future registrations', () => {
    const events = cycle(start(), 8).filter((event: any) =>
      !(event.type === 'tool/call' && event.data.name === 'os_monitor_register'))
    expect(inspect(events)).toBeUndefined()
  })
  it('does not warn on repeated reads after a few independent subscriptions were registered once', () => {
    const events = cycle(start(), 8)
    let registrations = 0
    const limited = events.filter((event: any) => event.type !== 'tool/call' || event.data.name !== 'os_monitor_register' || ++registrations <= 2)
    limited.push({ type: 'user/message', data: { source: { kind: 'android_event_wait_guard' } } })
    expect(inspect(limited)).toBeUndefined()
  })
})
