import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { once } from 'node:events'
import type { Server } from 'node:http'
import { Context } from '@deepseek-ai/cordis'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AgentClientService } from './client.js'
import { NotificationTriage, type EventChoice } from './event-triage.js'
import { ClientSessionEventFeed, QuerySessionService } from './sessions.js'
import { TaskActivationStore } from './task-activation.js'
import { SessionTaskStore } from './tasks.js'
import type { JsonObject } from './wire.js'

const roots: string[] = []
afterEach(() => roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })))
function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>(done => { resolve = done })
  return { promise, resolve }
}
function fixture() {
  const root = mkdtempSync(join(tmpdir(), 'runtime-activity-')); roots.push(root)
  const sid = 'osa_activity-integration'
  const store = new SessionTaskStore(root)
  const task = store.create(sid, 'create', { title: 'A delegated task', summary: 'Wait for the real message', status: 'waiting' })
  const activation = new TaskActivationStore(join(root, 'current', 'activation.json'), () => store.list(true))
  activation.bind(sid, 'mon-actual', [task.task_id])
  const classification = deferred<EventChoice[]>()
  const classify = vi.fn(async () => classification.promise)
  const triage = new NotificationTriage(join(root, 'current', 'event-triage.json'), store, activation, classify)
  const flush = deferred<void>()
  const feed = new ClientSessionEventFeed(); feed.ensure(sid, 'idle')
  const agent: any = { id: sid, status: 'idle', inbox: { hasPending: false }, session: { events: [] } }
  agent.followup = vi.fn(() => { agent.inbox.hasPending = true })
  agent.runMaintenance = async (operation: () => Promise<void>) => operation()
  const service = Object.assign(Object.create(QuerySessionService.prototype), {
    queues: new Map(), reloadTail: Promise.resolve(), routingGeneration: 0,
    clearInFlight: undefined, notificationsPaused: false, notificationTriage: triage,
    clientEvents: feed, ownedSessions: new Set([sid]), config: {},
    assistantRouter: { touch: vi.fn() }, agentFor: async () => ({ agent }),
    harness: { roots: () => [agent], flush: vi.fn(async () => flush.promise) },
    ctx: { osTasks: { store, activation }, osToolDisclosure: { prepare: vi.fn(async () => {}) },
      osAndroid: { send: vi.fn(async () => {}) } },
  }) as QuerySessionService
  const body = (suffix: string): JsonObject => ({ event_id: 'event-' + suffix, session_id: sid,
    monitor_id: 'mon-actual', matched_monitor_ids: ['mon-actual'], source: 'notification',
    event_type: 'posted', package: 'actual.message.app', summary: 'An actual message arrived.',
    observation_id: 'observation-' + suffix, observation: { text: 'The actual update ' + suffix, post_time: 100 },
    notification_recipients: [{ session_id: sid, monitor_ids: ['mon-actual'] }] })
  const enqueue = (suffix: string) => {
    Reflect.get(QuerySessionService.prototype, 'enqueueEvent').call(service, { body: body(suffix) })
    return Reflect.get(service, 'queues').get(sid) as Promise<void>
  }
  return { service, task, agent, triage, classify, classification, flush, feed, enqueue, body }
}

describe('arrived runtime activity, independent of future task requirements', () => {
  it('covers slow real triage, dispatch persistence, and the executor inbox without an idle gap', async () => {
    const f = fixture()
    const work = f.enqueue('one')
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { ingress: 1 } })
    await vi.waitFor(() => expect(f.classify).toHaveBeenCalledOnce())
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { notification_triage: 1 } })
    f.classification.resolve([{ task_id: f.task.task_id, mode: 'execute' }])
    await vi.waitFor(() => expect(f.agent.followup).toHaveBeenCalledOnce())
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { ingress: 1, sessions: 1 } })
    f.flush.resolve(); await work
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { ingress: 0, notification_triage: 0, sessions: 1 } })
    f.agent.inbox.hasPending = false; f.agent.status = 'running'
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { sessions: 1 } })
    f.agent.status = 'idle'
    expect(f.service.activityStatus()).toMatchObject({ idle: true })
  })

  it('tracks a queued arrival immediately, then settles ignored notifications without a model turn', async () => {
    const f = fixture()
    const first = f.enqueue('one')
    await vi.waitFor(() => expect(f.classify).toHaveBeenCalledOnce())
    const second = f.enqueue('two')
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { ingress: 2 } })
    f.classification.resolve([{ task_id: f.task.task_id, mode: 'ignore' }])
    await Promise.all([first, second])
    expect(f.agent.followup).not.toHaveBeenCalled()
    expect(f.service.activityStatus()).toMatchObject({ idle: true, pending: { ingress: 0, notification_triage: 0 } })
  })

  it('counts classifications queued behind another plan before they start executing', async () => {
    const f = fixture()
    const first = f.triage.decide(f.body('one'), [f.task.task_id])
    await vi.waitFor(() => expect(f.classify).toHaveBeenCalledOnce())
    const second = f.triage.decide(f.body('two'), [f.task.task_id])
    expect(f.triage.pendingCount()).toBe(2)
    f.classification.resolve([{ task_id: f.task.task_id, mode: 'ignore' }])
    await Promise.all([first, second])
    expect(f.triage.pendingCount()).toBe(0)
  })

  it('does not count dormant monitored tasks, waiting users, or the status request itself', () => {
    const f = fixture()
    const initial = f.service.activityStatus()
    expect(initial).toMatchObject({ idle: true })
    expect(f.service.activityStatus()).toEqual(initial)
    expect(f.classify).not.toHaveBeenCalled()
    f.feed.project(String(f.agent.id), { seq: 1, time: new Date().toISOString(), type: 'tool/call',
      data: { turn: 1, step: 1, callId: 'question-one', name: 'ask_user_question', arguments: '{}' } } as SessionEvent)
    f.agent.status = 'running'
    expect(f.service.activityStatus()).toMatchObject({ idle: true, waiting_user_sessions: 1 })
  })

  it('keeps an offered public output pending until Android projection settles', async () => {
    const f = fixture(), write = deferred<void>()
    const send = vi.fn(async () => write.promise)
    Object.assign(f.service, { outputTail: Promise.resolve(), clientAnswers: { publish: vi.fn() },
      ctx: { osAndroid: { connected: true, send } } })
    Reflect.get(QuerySessionService.prototype, 'enqueueOutput').call(f.service, 'agent.idle', { session_id: f.agent.id })
    expect(f.service.activityStatus()).toMatchObject({ idle: false, pending: { output_writes: 1 } })
    await vi.waitFor(() => expect(send).toHaveBeenCalledOnce())
    expect(f.service.activityStatus()).toMatchObject({ idle: false })
    write.resolve(); await Reflect.get(f.service, 'outputTail')
    expect(f.service.activityStatus()).toMatchObject({ idle: true, pending: { output_writes: 0 } })
  })
})

describe('public status includes the durable Android outbox', () => {
  async function status(pendingCount: unknown) {
    const root = mkdtempSync(join(tmpdir(), 'runtime-activity-http-')); roots.push(root)
    const tokenPath = join(root, 'client.token'), ctx = new Context()
    ctx.provide('logger', { info: vi.fn() })
    ctx.provide('osAndroid', { connected: true, request: vi.fn(async () => ({ body: {
      pending_delivery_count: pendingCount, agent_enabled: true,
    } })) })
    const pending = { ingress: 0, notification_triage: 0, query_routing: 0, session_reload: 0,
      output_writes: 0, clearing: 0, sessions: 0 }
    ctx.provide('osSessions', { clientAnswerStreamId: () => 'answer-stream', clientDeliveryStreamId: () => 'delivery-stream',
      activityStatus: () => ({ protocol: 'osnativeworld.runtime_activity.v1', revision: 0, idle: true, pending: { ...pending } }) })
    const service = new AgentClientService(ctx, { clientPort: 0, clientTokenPath: tokenPath })
    const server = Reflect.get(service, 'server') as Server
    if (!server.listening) await once(server, 'listening')
    try {
      const address = server.address() as { port: number }
      const response = await fetch(`http://127.0.0.1:${address.port}/v1/status`, {
        headers: { Authorization: `Bearer ${readFileSync(tokenPath, 'utf8').trim()}` },
      })
      expect(response.status).toBe(200)
      return (await response.json() as any).runtime.activity
    } finally { await new Promise<void>(resolve => server.close(() => resolve())) }
  }

  it('keeps already-generated events pending through phone transport backoff', async () => {
    expect(await status(1)).toMatchObject({ idle: false, pending: { android_delivery: 1 } })
    expect(await status(0)).toMatchObject({ idle: true, pending: { android_delivery: 0 } })
  })

  it.each([undefined, -1, true, '0', 1.5])('retains unknown/invalid phone outbox coverage (%s)', async count => {
    expect(await status(count)).toMatchObject({ idle: false, pending: { android_delivery: null } })
  })
})
