import { describe, expect, it } from 'vitest'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import { sessionEvents } from './harness.js'

const events = [{ type: 'turn/start', seq: 0, time: 1, data: { turn: 1 } }] as SessionEvent[]

describe('sessionEvents harness compatibility', () => {
  it('reads the DSH 0.1.1 events property', () => {
    expect(sessionEvents({ events } as unknown as Session)).toBe(events)
  })

  it('prefers the newer immutable snapshot API', () => {
    const oldEvents: SessionEvent[] = []
    expect(sessionEvents({ events: oldEvents, snapshotEvents: () => events } as unknown as Session)).toBe(events)
  })

  it('fails clearly for an unsupported harness session', () => {
    expect(() => sessionEvents({} as Session)).toThrow(/event snapshot/u)
  })
})
