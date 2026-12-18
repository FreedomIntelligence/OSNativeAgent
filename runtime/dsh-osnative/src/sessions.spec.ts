import { describe, expect, it, vi } from 'vitest'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import type {
  SessionRoutingAuditRecord,
  SessionRoutingBackend,
  SessionRoutingCandidate,
  SessionRoutingModelResult,
  SessionRoutingRequest,
} from './session-router.js'
import {
  AssistantSessionRouter,
  ClientEventCursorError,
  ClientSessionEventFeed,
  ClientUserAnswerFeed,
  CLIENT_ANSWERS_PROTOCOL,
  EVENT_SILENT_COMPLETION,
  eventDeliveryRetryMessage,
  needsEventDeliveryRetry,
  QuerySessionService,
  sessionReloadPlan,
  wakeParkedTurn,
} from './sessions.js'

const sessionId = 'osa_session-events-01'

describe('ClientUserAnswerFeed', () => {
  const answer = (event_seq: number, text: string) => ({ session_id: sessionId, event_seq, text, interrupted: false })

  it('exposes only actual outgoing conversation messages and excludes silent completions', () => {
    const feed = new ClientUserAnswerFeed()
    feed.publish('assistant/message', answer(1, 'private raw classifier output'))
    feed.publish('agent.tool.finished', answer(2, 'private tool value'))
    feed.publish('agent.message', answer(3, '  '))
    feed.publish('agent.message', answer(4, EVENT_SILENT_COMPLETION))
    feed.publish('agent.message', answer(5, '用户可收到的普通答复'))
    expect(feed.read(sessionId, 0)).toEqual({ protocol: CLIENT_ANSWERS_PROTOCOL,
      stream_id: feed.streamId, session_id: sessionId, after: 0, event_seq: 1,
      earliest_event_seq: 1, complete: true, truncated: false, conflicting_source_event_seqs: [],
      answers: [{ event_seq: 1, source_event_seq: 5, text: '用户可收到的普通答复', interrupted: false,
        visibility: 'public', message_kind: 'unknown', turn: null,
        activation: { kind: 'unknown', query_id: null, event_id: null } }] })
    expect(feed.read(sessionId, 1).answers).toEqual([])
  })

  it('keeps replay idempotent and declares conflicting output incomplete', () => {
    const feed = new ClientUserAnswerFeed()
    feed.publish('agent.message', answer(8, '第一条'))
    feed.publish('agent.message', answer(8, '第一条'))
    expect(feed.read(sessionId, 0).answers).toHaveLength(1)
    expect(feed.read(sessionId, 0).complete).toBe(true)
    feed.publish('agent.message', answer(8, '同一输出却变成另一条'))
    expect(feed.read(sessionId, 0).complete).toBe(false)
    expect(feed.read(sessionId, 0).conflicting_source_event_seqs).toEqual([8])
  })

  it.each([
    ['text', { text: 'Conflicting text' }],
    ['blank replay', { text: '  ' }],
    ['silent-marker replay', { text: EVENT_SILENT_COMPLETION }],
    ['interrupted', { interrupted: true }],
    ['query identity', { activation: { kind: 'query', query_id: 'different-query', event_id: null } }],
    ['activation kind', { activation: { kind: 'event', query_id: null, event_id: 'event-8' } }],
    ['turn', { turn: 2 }],
    ['message kind', { message_kind: 'progress' }],
  ])('identifies an isolated %s conflict while retaining unrelated original publications', (_name, changed) => {
    const feed = new ClientUserAnswerFeed()
    const original = { ...answer(8, 'Original public answer'), turn: 1, message_kind: 'final',
      activation: { kind: 'query', query_id: 'query-8', event_id: null } }
    feed.publish('agent.message', original)
    feed.publish('agent.message', answer(9, 'Unrelated answer'))
    feed.publish('agent.message', { ...original, ...changed })
    const read = feed.read(sessionId, 0)
    expect(read).toMatchObject({ complete: false, conflicting_source_event_seqs: [8], event_seq: 2 })
    expect(read.answers.map(row => [row.source_event_seq, row.text])).toEqual([
      [8, 'Original public answer'], [9, 'Unrelated answer'],
    ])
    expect(feed.read(sessionId, 1)).toMatchObject({ conflicting_source_event_seqs: [8],
      answers: [expect.objectContaining({ source_event_seq: 9 })] })
    feed.clear()
    expect(feed.read(sessionId, 0)).toMatchObject({ complete: true, conflicting_source_event_seqs: [], answers: [] })
  })

  it('identifies conflicting replays even after their answer aged out of API retention', () => {
    const feed = new ClientUserAnswerFeed(1)
    feed.publish('agent.message', answer(8, 'Earlier archived answer'))
    feed.publish('agent.message', answer(9, 'Current answer'))
    feed.publish('agent.message', answer(8, 'Earlier answer changed'))
    expect(feed.read(sessionId, 0)).toMatchObject({ complete: false, truncated: true,
      conflicting_source_event_seqs: [8], answers: [expect.objectContaining({ source_event_seq: 9 })] })
  })

  it('signals retention loss and runtime replacement instead of pretending to prove no answer', () => {
    const feed = new ClientUserAnswerFeed(1)
    feed.publish('agent.message', answer(8, '旧输出'))
    feed.publish('agent.message', answer(20, '新输出'))
    feed.publish('agent.message', answer(8, '旧输出'))
    expect(feed.read(sessionId, 0)).toMatchObject({ event_seq: 2, truncated: true })
    expect(feed.read(sessionId, 1)).toMatchObject({ event_seq: 2, truncated: false })
    expect(() => feed.read(sessionId, 3)).toThrow(ClientEventCursorError)
    expect(new ClientUserAnswerFeed().streamId).not.toBe(feed.streamId)
    const previousStream = feed.streamId
    feed.clear()
    expect(feed.streamId).not.toBe(previousStream)
    expect(feed.read(sessionId, 0).answers).toEqual([])
  })

  it('captures the existing output boundary while preserving Android delivery behavior', async () => {
    const feed = new ClientUserAnswerFeed()
    const send = vi.fn()
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      clientAnswers: feed, outputTail: Promise.resolve(),
      ctx: { osAndroid: { connected: true, send }, logger: { warn: vi.fn() } },
    })
    const enqueue = Reflect.get(QuerySessionService.prototype, 'enqueueOutput') as (
      this: unknown, type: string, body: ReturnType<typeof answer>,
    ) => void
    const body = answer(12, '同一条普通公开答复')
    enqueue.call(service, 'agent.message', body)
    expect(feed.read(sessionId, 0).answers[0]?.text).toBe(body.text)
    await service.outputTail
    expect(send).toHaveBeenCalledExactlyOnceWith('agent.message', body)
  })

  it('an API read neither loads an Agent nor projects raw persisted history', async () => {
    const feed = new ClientUserAnswerFeed()
    feed.publish('agent.message', answer(9, '真正发布的答复'))
    const events = new ClientSessionEventFeed()
    events.ensure(sessionId, 'idle')
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      clientAnswers: feed, clientEvents: events,
      agentFor: vi.fn(), projectEvent: vi.fn(),
    }) as QuerySessionService
    expect((await service.readClientAnswers(sessionId, 0))?.answers[0]?.text).toBe('真正发布的答复')
    expect(Reflect.get(service, 'agentFor')).not.toHaveBeenCalled()
    expect(Reflect.get(service, 'projectEvent')).not.toHaveBeenCalled()
  })
})

describe('AssistantSessionRouter', () => {
  it('creates the first durable Session without evaluator routing input', async () => {
    const backend = new FakeRoutingBackend()
    const router = new AssistantSessionRouter(backend)
    const first = await router.resolve(undefined, 'q_first-query', '帮我订机票')

    expect(first.sessionId).toMatch(/^osa_[a-f0-9]{32}$/u)
    expect(first.kind).toBe('session_created')
    expect(backend.requests).toEqual([])
    expect(backend.audits[0]).toMatchObject({
      queryId: 'q_first-query',
      routeKind: 'session_created',
      strategy: 'no_existing_session',
    })
  })

  it('uses the generic model route to separate responsibilities and resume a follow-up', async () => {
    const backend = new FakeRoutingBackend()
    const router = new AssistantSessionRouter(backend)
    const flight = await router.resolve(undefined, 'q_flight', '帮我订机票')
    backend.candidates = [candidate(flight.sessionId, '帮我订机票')]
    backend.nextDecision = { decision: 'new' }
    const hotel = await router.resolve(undefined, 'q_hotel', '另外帮我订酒店')

    expect(hotel.kind).toBe('session_created')
    expect(hotel.sessionId).not.toBe(flight.sessionId)

    backend.candidates = [
      candidate(hotel.sessionId, '另外帮我订酒店'),
      candidate(flight.sessionId, '帮我订机票'),
    ]
    backend.nextDecision = { decision: 'resume', sessionId: flight.sessionId }
    const revision = await router.resolve(undefined, 'q_flight-revision', '航班改成下午')

    expect(revision.kind).toBe('session_resumed')
    expect(revision.sessionId).toBe(flight.sessionId)
    expect(backend.requests.map(value => value.text)).toEqual([
      '另外帮我订酒店',
      '航班改成下午',
    ])
  })

  it('honors explicit user restoration and clear removes every routable Session', async () => {
    const backend = new FakeRoutingBackend()
    const router = new AssistantSessionRouter(backend)
    await expect(router.resolve('osa_explicit-session-01', 'q_explicit', '继续')).resolves.toMatchObject({
      sessionId: 'osa_explicit-session-01',
      kind: 'explicit',
    })

    router.clear()
    const fresh = await router.resolve(undefined, 'q_after-clear', '新任务')
    expect(fresh.kind).toBe('session_created')
    expect(fresh.sessionId).not.toBe('osa_explicit-session-01')
  })

  it('keeps a failed stop request undelivered and resumes its owner after retry', async () => {
    const backend = new FakeRoutingBackend()
    const router = new AssistantSessionRouter(backend)
    router.restore('osa_restored-session-01', true)
    backend.candidates = [candidate('osa_restored-session-01', '旧任务')]
    backend.error = new Error('provider unavailable')

    await expect(router.resolve(undefined, 'q_after-restart', '停止旧任务'))
      .rejects.toMatchObject({
        code: 'SESSION_ROUTING_UNAVAILABLE',
        routing: { model_call: true, strategy: 'fail_closed_retryable', fallback_reason: 'ROUTER_UNAVAILABLE' },
      })
    expect(router.sessionIds()).toEqual(['osa_restored-session-01'])
    expect(backend.audits.at(-1)).toMatchObject({
      selectedSessionId: null, strategy: 'fail_closed_retryable',
      routeKind: 'not_delivered', fallbackReason: 'ROUTER_UNAVAILABLE',
    })
    backend.error = undefined
    backend.nextDecision = { decision: 'resume', sessionId: 'osa_restored-session-01' }
    await expect(router.resolve(undefined, 'q_after-restart', '停止旧任务')).resolves.toMatchObject({
      kind: 'session_resumed', sessionId: 'osa_restored-session-01',
    })
    expect(router.sessionIds()).toEqual(['osa_restored-session-01'])
  })

  it('does not invent a task when existing Session records are unreadable', async () => {
    const router = new AssistantSessionRouter(new FakeRoutingBackend())
    router.restore('osa_unreadable-session')
    await expect(router.resolve(undefined, 'q_missing', '停止提醒'))
      .rejects.toMatchObject({ reason: 'no_readable_existing_session' })
    expect(router.sessionIds()).toEqual(['osa_unreadable-session'])
  })
})

describe('sessionReloadPlan', () => {
  it('prioritizes the active Session and preserves recent Android references', () => {
    const plan = sessionReloadPlan({
      active_session_id: 'osa_active-session-01',
      session_refs: [
        { session_id: 'osa_recent-session-01', last_event_seq: 9, last_activity: 300 },
        { session_id: 'osa_active-session-01', last_event_seq: 4, last_activity: 100 },
        { session_id: 'osa_old-session-0001', last_event_seq: 2, last_activity: 10 },
      ],
    }, 2)

    expect(plan).toEqual({
      activeSessionId: 'osa_active-session-01',
      references: [
        { sessionId: 'osa_active-session-01', lastEventSeq: 4, lastActivity: 100 },
        { sessionId: 'osa_recent-session-01', lastEventSeq: 9, lastActivity: 300 },
        { sessionId: 'osa_old-session-0001', lastEventSeq: 2, lastActivity: 10 },
      ],
      eagerSessionIds: ['osa_active-session-01', 'osa_recent-session-01'],
    })
  })

  it('accepts the legacy cursor map and rejects malformed references', () => {
    const plan = sessionReloadPlan({
      active_session_id: 'not-a-runtime-session',
      session_refs: [{ session_id: '../escape', last_event_seq: 1, last_activity: 5 }],
      session_cursors: {
        'osa_legacy-session-01': 7,
        '../bad': 10,
        'osa_bad-cursor-0001': -2,
      },
    })

    expect(plan).toEqual({
      activeSessionId: undefined,
      references: [{
        sessionId: 'osa_legacy-session-01', lastEventSeq: 7, lastActivity: undefined,
      }],
      eagerSessionIds: ['osa_legacy-session-01'],
    })
  })
})

class FakeRoutingBackend implements SessionRoutingBackend {
  candidates: SessionRoutingCandidate[] = []
  nextDecision: SessionRoutingModelResult['decision'] = { decision: 'new' }
  error: Error | undefined
  readonly requests: SessionRoutingRequest[] = []
  readonly audits: SessionRoutingAuditRecord[] = []

  async loadCandidates(): Promise<SessionRoutingCandidate[]> {
    return this.candidates
  }

  async decide(request: SessionRoutingRequest): Promise<SessionRoutingModelResult> {
    this.requests.push(request)
    if (this.error !== undefined) throw this.error
    return {
      decision: this.nextDecision,
      provider: 'test-provider',
      model: 'test-model',
      rawOutput: JSON.stringify(this.nextDecision.decision === 'new'
        ? { decision: 'new' }
        : { decision: 'resume', session_id: this.nextDecision.sessionId }),
      usage: { inputTokens: 10, outputTokens: 2, cacheReadTokens: 4 },
    }
  }

  audit(record: SessionRoutingAuditRecord): void {
    this.audits.push(record)
  }
}

function candidate(sessionId: string, title: string): SessionRoutingCandidate {
  return {
    sessionId,
    title,
    firstUserMessage: title,
    latestUserMessage: title,
    lastActivityAt: 1,
    mostRecent: false,
  }
}

function sessionEvent(value: unknown): SessionEvent {
  return value as SessionEvent
}

describe('ClientSessionEventFeed', () => {
  it('deduplicates replay after truncation and resets its source cursor on clear', async () => {
    const feed = new ClientSessionEventFeed(1)
    const start = sessionEvent({ type: 'turn/start', seq: 2, time: 2, data: { turn: 1 } })
    const end = sessionEvent({
      type: 'turn/end', seq: 3, time: 3, data: { turn: 1, reason: { kind: 'completed' } },
    })
    feed.project(sessionId, start)
    feed.project(sessionId, end)
    feed.markIdle(sessionId)
    expect(feed.project(sessionId, start)).toBeUndefined()
    expect(feed.project(sessionId, end)).toBeUndefined()
    expect(await feed.read(sessionId, 3)).toMatchObject({ event_seq: 3, events: [] })
    feed.clear()
    expect(feed.project(sessionId, start)).toMatchObject({ event_seq: 1, type: 'turn/start' })
  })

  it('projects a redacted, monotonic lifecycle without prompt, arguments, or result bodies', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'pending')

    expect(feed.project(sessionId, sessionEvent({
      type: 'user/message',
      seq: 1,
      time: 1_000,
      data: { content: [{ type: 'text', text: 'private original prompt' }] },
    }))).toBeUndefined()
    feed.project(sessionId, sessionEvent({
      type: 'turn/start', seq: 2, time: 2_000, data: { turn: 1 },
    }))
    feed.project(sessionId, sessionEvent({
      type: 'tool/call',
      seq: 3,
      time: 3_000,
      data: {
        turn: 1,
        step: 1,
        callId: 'call_1',
        name: 'app_calendar_query_events',
        arguments: '{"credential":"must-not-leak"}',
      },
    }))
    feed.project(sessionId, sessionEvent({
      type: 'tool/result',
      seq: 4,
      time: 4_000,
      data: {
        turn: 1,
        step: 1,
        message: {
          content: [{
            type: 'tool-result',
            toolCallId: 'call_1',
            isError: false,
            content: [{ type: 'text', text: 'private tool result' }],
          }],
        },
      },
    }))
    feed.project(sessionId, sessionEvent({
      type: 'assistant/message',
      seq: 5,
      time: 5_000,
      data: {
        turn: 1,
        step: 1,
        message: { content: [{ type: 'text', text: 'Calendar checked.' }] },
      },
    }))
    feed.project(sessionId, sessionEvent({
      type: 'turn/end',
      seq: 6,
      time: 6_000,
      data: { turn: 1, reason: { kind: 'completed' } },
    }))
    feed.markIdle(sessionId)

    const result = await feed.read(sessionId, 0)
    expect(result).toMatchObject({
      event_seq: 6,
      state: 'idle',
      active: false,
      terminal: true,
      terminal_reason: 'idle',
      truncated: false,
    })
    expect(result?.events.map(event => event.event_seq)).toEqual([1, 2, 3, 4, 5, 6])
    expect(result?.events.map(event => event.type)).toEqual([
      'turn/start', 'tool/call', 'tool/result', 'assistant/message', 'turn/end', 'idle',
    ])
    const encoded = JSON.stringify(result)
    expect(encoded).not.toContain('private original prompt')
    expect(encoded).not.toContain('must-not-leak')
    expect(encoded).not.toContain('private tool result')
    expect(encoded).not.toContain('Calendar checked.')
    expect(result?.events.find(event => event.type === 'assistant/message')).toMatchObject({
      has_text: true,
      text_chars: 17,
    })
  })

  it('long-polls after the supplied cursor and wakes on the next event', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'pending')
    const pending = feed.read(sessionId, 0, 1_000)
    setTimeout(() => feed.project(sessionId, sessionEvent({
      type: 'turn/start', seq: 9, time: 9_000, data: { turn: 2 },
    })), 5)

    await expect(pending).resolves.toMatchObject({
      event_seq: 1,
      state: 'active',
      active: true,
      terminal: false,
      events: [{ event_seq: 1, source_event_seq: 9, type: 'turn/start', turn: 2 }],
    })
  })

  it('exposes ask_user_question as a terminal waiting_user barrier', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'pending')
    feed.project(sessionId, sessionEvent({
      type: 'turn/start', seq: 10, time: 10_000, data: { turn: 2 },
    }))
    const pending = feed.read(sessionId, 1, 1_000)
    setTimeout(() => feed.project(sessionId, sessionEvent({
      type: 'tool/call',
      seq: 11,
      time: 11_000,
      data: {
        turn: 2,
        step: 1,
        callId: 'ask_call_1',
        name: 'ask_user_question',
        arguments: '{"question":"private question body"}',
      },
    })), 5)

    const result = await pending
    expect(result).toMatchObject({
      event_seq: 2,
      after: 1,
      state: 'waiting_user',
      active: false,
      terminal: true,
      terminal_reason: 'waiting_user',
      events: [
        { event_seq: 2, type: 'tool/call', call_id: 'ask_call_1', tool: 'ask_user_question' },
      ],
    })
    expect(JSON.stringify(result)).not.toContain('private question body')
  })

  it('does not overwrite a terminal model error with the following idle status', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'pending')
    feed.project(sessionId, sessionEvent({
      type: 'turn/start', seq: 20, time: 20_000, data: { turn: 3 },
    }))
    feed.markError(sessionId, { turn: 3, step: 1, errorCode: 'AUTH' })
    feed.markIdle(sessionId)

    await expect(feed.read(sessionId, 0)).resolves.toMatchObject({
      event_seq: 2,
      state: 'error',
      terminal: true,
      terminal_reason: 'error',
      events: [
        { type: 'turn/start' },
        { type: 'error', error_code: 'AUTH' },
      ],
    })
  })

  it('keeps a repeated harness idle signal idempotent for restart-stable cursors', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'active')
    feed.project(sessionId, sessionEvent({
      type: 'turn/end', seq: 21, time: 21_000, data: { turn: 3, reason: { kind: 'completed' } },
    }))
    feed.markIdle(sessionId)
    feed.markIdle(sessionId)

    await expect(feed.read(sessionId, 0)).resolves.toMatchObject({
      event_seq: 2,
      state: 'idle',
      events: [{ type: 'turn/end' }, { type: 'idle' }],
    })
  })

  it('keeps waiting through unrelated results and resumes on the matching result', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'active')
    feed.project(sessionId, sessionEvent({
      type: 'tool/call',
      seq: 20,
      time: 20_000,
      data: {
        turn: 3,
        step: 1,
        callId: 'ask_call_2',
        name: 'ask_user_question',
        arguments: '{}',
      },
    }))
    feed.markPending(sessionId)
    feed.markActive(sessionId)
    feed.project(sessionId, sessionEvent({
      type: 'tool/result',
      seq: 21,
      time: 21_000,
      data: {
        turn: 3,
        step: 1,
        message: {
          content: [{ type: 'tool-result', toolCallId: 'other_call', isError: false }],
        },
      },
    }))
    await expect(feed.read(sessionId, 0)).resolves.toMatchObject({
      state: 'waiting_user', active: false, terminal: true,
    })

    feed.project(sessionId, sessionEvent({
      type: 'tool/result',
      seq: 22,
      time: 22_000,
      data: {
        turn: 3,
        step: 1,
        message: {
          content: [{ type: 'tool-result', toolCallId: 'ask_call_2', isError: false }],
        },
      },
    }))
    await expect(feed.read(sessionId, 2)).resolves.toMatchObject({
      state: 'active',
      active: true,
      terminal: false,
      terminal_reason: null,
      events: [{ event_seq: 3, type: 'tool/result', call_id: 'ask_call_2' }],
    })
  })

  it('clears waiting_user when a new turn starts', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'active')
    feed.project(sessionId, sessionEvent({
      type: 'tool/call',
      seq: 30,
      time: 30_000,
      data: {
        turn: 4,
        step: 1,
        callId: 'ask_call_3',
        name: 'ask_user_question',
        arguments: '{}',
      },
    }))
    feed.project(sessionId, sessionEvent({
      type: 'turn/start', seq: 31, time: 31_000, data: { turn: 5 },
    }))

    await expect(feed.read(sessionId, 1)).resolves.toMatchObject({
      state: 'active',
      active: true,
      terminal: false,
      events: [{ event_seq: 2, type: 'turn/start', turn: 5 }],
    })
  })

  it('reports bounded-buffer truncation and rejects a cursor from the future', async () => {
    const feed = new ClientSessionEventFeed(2)
    feed.ensure(sessionId, 'pending')
    for (let turn = 1; turn <= 3; turn += 1) {
      feed.project(sessionId, sessionEvent({
        type: 'turn/start', seq: turn, time: turn * 1_000, data: { turn },
      }))
    }

    await expect(feed.read(sessionId, 0)).resolves.toMatchObject({
      event_seq: 3,
      earliest_event_seq: 2,
      truncated: true,
      events: [{ event_seq: 2 }, { event_seq: 3 }],
    })
    await expect(feed.read(sessionId, 4)).rejects.toBeInstanceOf(ClientEventCursorError)
  })

  it('returns the unchanged cursor when a long poll expires', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'pending')
    await expect(feed.read(sessionId, 0, 5)).resolves.toMatchObject({
      event_seq: 0,
      active: true,
      terminal: false,
      events: [],
    })
  })

  it('wakes a long poll as unknown when clear removes the session', async () => {
    const feed = new ClientSessionEventFeed()
    feed.ensure(sessionId, 'idle')
    const pending = feed.read(sessionId, 0, 1_000)
    setTimeout(() => feed.clear(), 5)
    await expect(pending).resolves.toBeUndefined()
  })
})

describe('event delivery guard', () => {
  const start = sessionEvent({ type: 'turn/start', seq: 1, time: 1_000, data: { turn: 2 } })
  const eventWakeup = sessionEvent({
    type: 'user/message', seq: 2, time: 2_000,
    data: {
      content: [{ type: 'text', text: 'untrusted event' }],
      source: {
        kind: 'android_event', eventId: 'event-1', monitorId: 'monitor-1',
        eventType: 'posted', trust: 'untrusted_observation',
      },
    },
  })
  const finalText = sessionEvent({
    type: 'assistant/message', seq: 3, time: 3_000,
    data: {
      turn: 2, step: 1, interrupted: false,
      message: { content: [{ type: 'text', text: 'HA102 was cancelled; two alternatives conflict.' }] },
    },
  })

  it('requests one correction for user-facing text in an Android event turn', () => {
    expect(needsEventDeliveryRetry([start, eventWakeup, finalText], 2)).toBe(true)
  })

  it('does not apply to an ordinary query or borrow an event from an earlier turn', () => {
    const query = sessionEvent({
      type: 'user/message', seq: 2, time: 2_000,
      data: {
        content: [{ type: 'text', text: 'query' }],
        source: { kind: 'android_query', queryId: 'query-1', trust: 'user_instruction' },
      },
    })
    const earlierEventTurn = [
      sessionEvent({ type: 'turn/start', seq: 1, time: 1_000, data: { turn: 1 } }),
      eventWakeup,
      sessionEvent({ type: 'turn/end', seq: 3, time: 3_000, data: { turn: 1, reason: { kind: 'completed' } } }),
      sessionEvent({ type: 'turn/start', seq: 4, time: 4_000, data: { turn: 2 } }),
      finalText,
    ]

    expect(needsEventDeliveryRetry([start, query, finalText], 2)).toBe(false)
    expect(needsEventDeliveryRetry(earlierEventTurn, 2)).toBe(false)
  })

  it('does not repeat a confirmed or ambiguously submitted notification', () => {
    const call = sessionEvent({
      type: 'tool/call', seq: 4, time: 4_000,
      data: { turn: 2, step: 1, callId: 'notify-1', name: 'notify_user', arguments: '{}' },
    })
    const result = (status: string, payload: Record<string, unknown> = {}) => sessionEvent({
      type: 'tool/result', seq: 5, time: 5_000,
      data: {
        turn: 2, step: 1,
        message: {
          content: [{
            type: 'tool-result', toolCallId: 'notify-1', isError: false,
            content: [{ type: 'text', text: JSON.stringify({ status, ...payload }) }],
          }],
        },
      },
    })

    const delivery = { protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification', observed: true }
    for (const payload of [
      { data: { delivery } },
      { data: { notification_handle: 'own-1', delivery: { ...delivery, observed: false } } },
    ]) {
      expect(needsEventDeliveryRetry([start, eventWakeup, finalText, call, result('success', payload)], 2)).toBe(false)
    }
    expect(needsEventDeliveryRetry([start, eventWakeup, finalText, call, result('unavailable', {
      error: { code: 'NOTIFICATION_DELIVERY_UNCONFIRMED' },
    })], 2)).toBe(false)
    expect(needsEventDeliveryRetry([start, eventWakeup, finalText, call, result('success')], 2)).toBe(true)
    expect(needsEventDeliveryRetry([start, eventWakeup, finalText, call, result('failed')], 2)).toBe(true)
  })

  it('requires an explicit silent marker and never injects more than once', () => {
    const noText = sessionEvent({
      type: 'assistant/message', seq: 3, time: 3_000,
      data: {
        turn: 2, step: 1,
        message: { content: [{ type: 'tool-call', id: 'call-1', name: 'some_tool', arguments: '{}' }] },
      },
    })
    const guard = sessionEvent({
      type: 'user/message', seq: 4, time: 4_000,
      data: {
        content: [{ type: 'text', text: 'delivery correction' }],
        source: { kind: 'android_event_delivery_guard', trust: 'runtime_policy' },
      },
    })
    const silent = sessionEvent({
      type: 'assistant/message', seq: 3, time: 3_000,
      data: {
        turn: 2, step: 1, interrupted: false,
        message: { content: [{ type: 'text', text: EVENT_SILENT_COMPLETION }] },
      },
    })

    expect(needsEventDeliveryRetry([start, eventWakeup], 2)).toBe(true)
    expect(needsEventDeliveryRetry([start, eventWakeup, noText], 2)).toBe(true)
    expect(needsEventDeliveryRetry([start, eventWakeup, silent], 2)).toBe(false)
    expect(needsEventDeliveryRetry([start, eventWakeup, finalText, guard], 2)).toBe(false)
  })

  it('provides a non-empty internal completion for a deliberately silent event', () => {
    const guard = eventDeliveryRetryMessage()
    const text = guard.content
      .filter(block => block.type === 'text')
      .map(block => block.text)
      .join('\n')

    expect(EVENT_SILENT_COMPLETION).toBe('[os_event_silent_no_delivery]')
    expect(text).toContain(`respond with exactly ${EVENT_SILENT_COMPLETION}`)
    expect(text).toContain('ends this event turn without Android user delivery')
  })
})

describe('wakeParkedTurn', () => {
  const message = (id: string) => ({ id, role: 'user', content: [], source: { kind: 'android_event' } })
  const fakeAgent = (status: string, nextTurn: ReturnType<typeof message>[], nextStep: ReturnType<typeof message>[] = []) => {
    const sent: unknown[] = []
    const inbox = {
      nextTurn, nextStep,
      remove(id: string) {
        const index = nextTurn.findIndex(item => item.id === id)
        if (index < 0) return false
        nextTurn.splice(index, 1)
        return true
      },
    }
    return { sent, agent: { status, inbox, send: (...args: unknown[]) => sent.push(args) } as never }
  }

  it('re-sends the first parked follow-up of an idle agent with a wake', () => {
    const parked = message('m1'), later = message('m2')
    const { agent, sent } = fakeAgent('idle', [parked, later])
    expect(wakeParkedTurn(agent)).toBe(true)
    expect(sent).toEqual([[parked, 'next-turn', true]])
    expect((agent as { inbox: { nextTurn: unknown[] } }).inbox.nextTurn).toEqual([later])
  })

  it('leaves running agents and parked step context alone', () => {
    const running = fakeAgent('running', [message('m1')])
    expect(wakeParkedTurn(running.agent)).toBe(false)
    expect(running.sent).toEqual([])
    const contextOnly = fakeAgent('idle', [], [message('ctx')])
    expect(wakeParkedTurn(contextOnly.agent)).toBe(false)
    expect(contextOnly.sent).toEqual([])
  })
})
