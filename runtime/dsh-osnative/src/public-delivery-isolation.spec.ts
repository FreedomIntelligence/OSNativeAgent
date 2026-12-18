import { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { ToolDefinition, ToolRunContext } from '@deepseek-ai/dsh-tools'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { describe, expect, it, vi } from 'vitest'
import { ClientDeliveryFeed } from './public-deliveries.js'
import { ClientSessionEventFeed, ClientUserAnswerFeed, QuerySessionService } from './sessions.js'
import { OsTools } from './tools.js'
import type { JsonObject } from './wire.js'
import type { WireFrame } from './wire.js'
import type { HarnessAgentHandle } from './harness.js'

const sessionId = 'osa_delivery-clear-old'
const observed: JsonObject = { status: 'success', data: { delivery: {
  protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification',
  submitted: true, submitted_at_ms: 100, observed: true, delivery_id: 'old-notification',
  text: 'Old run result', posted_at_ms: 101,
} } }

function fixture(waitForInvocation = true) {
  const ctx = new Context()
  const registered = new Map<string, ToolDefinition>()
  const result = Promise.withResolvers<JsonObject>()
  const disposeEntered = Promise.withResolvers<void>()
  const disposal = Promise.withResolvers<void>()
  let invocation!: Promise<unknown>
  const agent = { id: sessionId, status: 'idle', session: { id: sessionId, events: [] } } as unknown as Agent
  const dispose = vi.fn(async () => { disposeEntered.resolve(); await (waitForInvocation ? invocation : disposal.promise) })
  const deliveries = new ClientDeliveryFeed()
  const sessions = Object.assign(Object.create(QuerySessionService.prototype), {
    ctx: { osAndroid: { connected: false }, logger: { warn: vi.fn() } }, config: {},
    reloadTail: Promise.resolve(), outputTail: Promise.resolve(), routingGeneration: 0,
    harness: { live: vi.fn(() => agent) },
    handles: new Map([[sessionId, { agent, dispose }]]), ownedSessions: new Set([sessionId]),
    queues: new Map(), replayAfter: new Map(), preparedClientRoutes: new Map(),
    clientEvents: new ClientSessionEventFeed(), clientAnswers: new ClientUserAnswerFeed(),
    clientDeliveries: deliveries, assistantRouter: { clear: vi.fn(), restore: vi.fn() },
  }) as QuerySessionService
  ctx.provide('tools', { register: (tool: ToolDefinition) => { registered.set(tool.name, tool); return () => {} } })
  ctx.provide('osCapabilities', { list: () => [] })
  ctx.provide('osInvoker', { invoke: vi.fn(async () => await result.promise) })
  ctx.provide('osSessions', sessions)
  new OsTools(ctx, {})
  invocation = registered.get('notify_user')!.execute({ message: 'Old run result' }, {
    agent, callId: 'old-notify-call', signal: new AbortController().signal,
  } as unknown as ToolRunContext)
  return { sessions, result, invocation, disposeEntered, disposal, agent }
}

describe('public delivery stream isolation during asynchronous runtime clear', () => {
  it('discards a late old receipt after ownership was removed', async () => {
    const { sessions, result, invocation, disposeEntered, agent } = fixture()
    const previousStream = sessions.clientDeliveryStreamId()
    const clear = sessions.clearActive()
    await disposeEntered.promise
    expect(sessions.owns(agent)).toBe(false)
    result.resolve(observed)
    expect(await invocation).toEqual(observed)
    await clear
    expect(sessions.readClientDeliveries(0)).toMatchObject({ complete: true, events: [], gaps: [] })
    expect(sessions.clientDeliveryStreamId()).not.toBe(previousStream)
  })

  it.each([
    ['verified receipt', observed],
    ['unconfirmed submission', { status: 'unavailable', data: { delivery: {
      protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification',
      submitted: true, submitted_at_ms: 100, observed: false,
    } } } as JsonObject],
    ['missing platform proof', { status: 'failed', error: { code: 'NO_RECEIPT' } } as JsonObject],
  ])('discards an old %s after the same Session is restored in a new stream', async (_name, returned) => {
    const { sessions, result, invocation, disposeEntered, disposal, agent } = fixture(false)
    const clear = sessions.clearActive()
    await disposeEntered.promise
    // Reconnect cannot restore ownership while old producers are stopping.
    const agentFor = Reflect.get(QuerySessionService.prototype, 'agentFor') as
      (this: QuerySessionService, id: string, create: boolean) => Promise<unknown>
    await expect(agentFor.call(sessions, sessionId, false)).rejects.toMatchObject({ reason: 'RUNTIME_CLEARED' })
    expect(sessions.owns(agent)).toBe(false)
    // The remote broker result may arrive after the local handle has stopped.
    disposal.resolve()
    await clear
    await agentFor.call(sessions, sessionId, false)
    expect(sessions.owns(agent)).toBe(true)
    result.resolve(returned)
    expect(await invocation).toEqual(returned)
    expect(sessions.readClientDeliveries(0)).toMatchObject({ complete: true, event_seq: 0, events: [], gaps: [] })
    // A new invocation in the current stream remains publishable.
    sessions.recordClientDelivery(sessionId, 'new-notify-call', observed, sessions.clientDeliveryStreamId())
    expect(sessions.readClientDeliveries(0).events).toHaveLength(1)
  })

  it('does not turn a late rejected old invoker into a gap in the new stream', async () => {
    const { sessions, result, invocation, disposeEntered, disposal } = fixture(false)
    const clear = sessions.clearActive()
    await disposeEntered.promise
    disposal.resolve()
    await clear
    const agentFor = Reflect.get(QuerySessionService.prototype, 'agentFor') as
      (this: QuerySessionService, id: string, create: boolean) => Promise<unknown>
    await agentFor.call(sessions, sessionId, false)
    result.reject(new Error('Old broker connection failed'))
    await expect(invocation).rejects.toThrow('Old broker connection failed')
    expect(sessions.readClientDeliveries(0)).toMatchObject({ complete: true, events: [], gaps: [] })
  })

  it('drops reconnect references and late assistant events while clear stops old producers', async () => {
    const { sessions, result, invocation, disposeEntered, agent } = fixture()
    const clear = sessions.clearActive()
    await disposeEntered.promise
    const reload = Reflect.get(QuerySessionService.prototype, 'beginSessionReload') as
      (this: QuerySessionService, frame: WireFrame) => void
    reload.call(sessions, { body: { active_session_id: sessionId,
      session_refs: [{ session_id: sessionId, last_event_seq: 0, last_activity: 100 }] } } as unknown as WireFrame)
    const router = Reflect.get(sessions, 'assistantRouter') as { restore: ReturnType<typeof vi.fn> }
    expect(router.restore).not.toHaveBeenCalled()
    const project = Reflect.get(QuerySessionService.prototype, 'projectEvent') as
      (this: QuerySessionService, session: Agent['session'], event: SessionEvent) => void
    project.call(sessions, agent.session, { type: 'assistant/message', seq: 1, time: 100,
      data: { turn: 1, step: 1, message: { content: [{ type: 'text', text: 'Late old answer' }] } },
    } as unknown as SessionEvent)
    result.resolve(observed)
    await invocation
    await clear
    const feed = Reflect.get(sessions, 'clientAnswers') as ClientUserAnswerFeed
    expect(feed.read(sessionId, 0)).toMatchObject({ complete: true, answers: [] })
    expect(sessions.owns(agent)).toBe(false)
  })

  it.each(['during', 'after'])('disposes a stale resumed handle when its await completes %s clear', async phase => {
    const { sessions, result, invocation, disposeEntered, disposal, agent } = fixture(false)
    const resume = Promise.withResolvers<HarnessAgentHandle>()
    const staleDispose = vi.fn(async () => undefined)
    Reflect.set(sessions, 'harness', { live: () => undefined, resume: vi.fn(async () => await resume.promise) })
    const agentFor = Reflect.get(QuerySessionService.prototype, 'agentFor') as
      (this: QuerySessionService, id: string, create: boolean) => Promise<unknown>
    const pending = agentFor.call(sessions, sessionId, false)
    const clear = sessions.clearActive()
    await disposeEntered.promise
    if (phase === 'after') { disposal.resolve(); await clear }
    resume.resolve({ agent, dispose: staleDispose })
    await expect(pending).rejects.toMatchObject({ reason: 'RUNTIME_CLEARED' })
    expect(staleDispose).toHaveBeenCalledOnce()
    expect(sessions.owns(agent)).toBe(false)
    result.resolve(observed)
    await invocation
    disposal.resolve()
    await clear
    expect(sessions.readClientDeliveries(0)).toMatchObject({ complete: true, events: [], gaps: [] })
  })

  it.each([
    ['enqueueQuery', 'acceptQuery'], ['enqueueEvent', 'acceptEvent'],
  ])('does not accept an old %s frame whose Session queue opens after clear', async (enqueueName, acceptName) => {
    const { sessions, result, invocation, disposeEntered, disposal } = fixture(false)
    const blocked = Promise.withResolvers<void>()
    const queues = Reflect.get(sessions, 'queues') as Map<string, Promise<void>>
    queues.set(sessionId, blocked.promise)
    const accept = vi.fn(async () => undefined)
    Reflect.set(sessions, acceptName, accept)
    const enqueue = Reflect.get(QuerySessionService.prototype, enqueueName) as
      (this: QuerySessionService, frame: WireFrame) => void
    const oldFrame = { body: { session_id: sessionId, text: 'Old pending input' } } as unknown as WireFrame
    enqueue.call(sessions, oldFrame)
    const oldQueued = queues.get(sessionId)!
    const clear = sessions.clearActive()
    await disposeEntered.promise
    disposal.resolve()
    await clear
    const freshFrame = { body: { session_id: sessionId, text: 'Fresh input' } } as unknown as WireFrame
    enqueue.call(sessions, freshFrame)
    await queues.get(sessionId)
    expect(accept).toHaveBeenCalledExactlyOnceWith(freshFrame)
    blocked.resolve()
    await oldQueued
    expect(accept).toHaveBeenCalledExactlyOnceWith(freshFrame)
    result.resolve(observed)
    await invocation
  })

  it('settles an in-flight Android send and drops queued old answers before acknowledging clear', async () => {
    const { sessions, result, invocation, disposeEntered, disposal } = fixture(false)
    const sent = Promise.withResolvers<string>()
    const sendEntered = Promise.withResolvers<void>()
    const send = vi.fn().mockImplementationOnce(async () => { sendEntered.resolve(); return await sent.promise })
      .mockResolvedValue('written')
    const ctx = Reflect.get(sessions, 'ctx') as { osAndroid: { connected: boolean; send: typeof send } }
    ctx.osAndroid.connected = true
    ctx.osAndroid.send = send
    const enqueue = Reflect.get(QuerySessionService.prototype, 'enqueueOutput') as
      (this: QuerySessionService, type: string, body: JsonObject) => void
    enqueue.call(sessions, 'agent.message', { session_id: sessionId, event_seq: 1, text: 'First old answer' })
    await sendEntered.promise
    enqueue.call(sessions, 'agent.message', { session_id: sessionId, event_seq: 2, text: 'Queued old answer' })
    let finished = false
    const clear = sessions.clearActive().then(() => { finished = true })
    await disposeEntered.promise
    disposal.resolve()
    await new Promise<void>(resolve => setImmediate(resolve))
    expect(finished).toBe(false)
    sent.resolve('written')
    await clear
    expect(send).toHaveBeenCalledExactlyOnceWith('agent.message', expect.objectContaining({ text: 'First old answer' }))
    enqueue.call(sessions, 'agent.message', { session_id: sessionId, event_seq: 3, text: 'Fresh answer' })
    await Reflect.get(sessions, 'outputTail')
    expect(send).toHaveBeenLastCalledWith('agent.message', expect.objectContaining({ text: 'Fresh answer' }))
    const answers = Reflect.get(sessions, 'clientAnswers') as ClientUserAnswerFeed
    expect(answers.read(sessionId, 0).answers.map(row => row.text)).toEqual(['Fresh answer'])
    result.resolve(observed)
    await invocation
  })
})
