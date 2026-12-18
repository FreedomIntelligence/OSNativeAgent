import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import { Session, SessionId } from '@deepseek-ai/dsh-session'
import { createUserMessage } from '@deepseek-ai/dsh-llm'
import { ToolRuntime } from '@deepseek-ai/dsh-tools'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { IntentReviewService, installIntentReview, parseIntentDecision, recentEventObservations, type IntentClassifier } from './intent-review.js'
import { installAuthorization } from './authorization.js'
import { AndroidToolInvoker, BROKER_RESULT_SCHEMA } from './invoker.js'
import { SessionTaskStore } from './tasks.js'
import { sessionTaskInputs } from './task-inputs.js'
import type { CapabilityDescriptor } from './capabilities.js'
import type { JsonObject } from './wire.js'

const roots: string[] = []
afterEach(() => { for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true }); vi.restoreAllMocks(); vi.unstubAllEnvs() })
const allowed = { decision: 'allow' as const, reason: 'Within the delivered instruction', source_ids: [] }

function setup(classify: IntentClassifier = async () => allowed) {
  const root = mkdtempSync(join(tmpdir(), 'os-intent-review-')); roots.push(root)
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn(), section: vi.fn() })
  const tools = new ToolRuntime(ctx)
  const session = Session.create(SessionId('osa_intent-review-tests'))
  const agent: any = { id: session.id, ctx, session }
  ctx.provide('agents', { get: () => agent })
  ctx.provide('osSessions', { owns: (a: any) => a === agent })
  const add = (text: string) => session.append('user/message', createUserMessage({
    source: { kind: 'android_query', queryId: 'q-' + session.seq, trust: 'user_instruction' }, content: [{ type: 'text', text }],
  }), { surfaceOp: 'append' })
  add('Do not place the order before 18:00. On cancellation remove the temporary collection.')
  const store = new SessionTaskStore(join(root, 'tasks'))
  const task = store.create(String(session.id), 'task', { title: 'Order', summary: 'Waiting' }, sessionTaskInputs(session))
  ctx.provide('osTasks', { store, activation: { monitorTasks: (_s: string, id: string) => id === 'live' ? [task.task_id] : [] } })
  const descriptor = (toolName: string, capabilityId: string, sideEffect: string): CapabilityDescriptor => ({
    toolName, capabilityId, description: toolName, displayName: toolName, sideEffect, sensitivity: '', requiresUserPresence: false,
    modelInputSchema: {}, providerOutputSchema: {}, backend: 'OS_NATIVE_SYSTEM_API', availability: 'available', raw: {},
  })
  const catalog = [descriptor('create_order', 'demo.orders/create', 'reversible'),
    descriptor('gui_click', 'gui.click', 'reversible'), descriptor('read_order', 'demo.orders/read', 'none')]
  ctx.provide('osCapabilities', { list: () => catalog })
  let writeResult: (body: JsonObject) => JsonObject = () => ({ status: 'success', data: { done: true } })
  const request = vi.fn(async (_type: string, body: JsonObject) => ({ type: 'tool.result', body: {
    session_id: body.session_id, call_id: body.call_id,
    result: body.capability_id === 'system.context.get' ? { status: 'success', data: { time_locale: { time: '2027-07-10T17:00:00+08:00' } } }
      : body.capability_id === 'os.monitor.list' ? { status: 'success', data: { monitors: [{ monitor_id: 'live', enabled: true }] } }
      : body.capability_id === 'gui.observe' ? { status: 'success', data: { tree: 'Book now' } }
      : writeResult(body),
  } }))
  ctx.provide('osAndroid', { request, send: vi.fn() })
  const invoker = new AndroidToolInvoker(ctx, {})
  installAuthorization(ctx, { enabled: true, bypass: true, bypassSensitive: true }, root)
  const classifier = vi.fn(classify)
  const review = new IntentReviewService(ctx, { trajectoryRoot: root }, classifier)
  let afterUpdateCheck: string | undefined
  for (const item of [...catalog, descriptor('os_monitor_remove', 'os.monitor.remove', 'reversible'),
    descriptor('os_task_update', 'os_task_update', 'reversible'), descriptor('os_call', 'os_call', 'reversible')]) {
    tools.register({ name: item.toolName, description: '', parameters: {}, output: { schema: BROKER_RESULT_SCHEMA,
      render: (_a, value) => [{ type: 'text', text: JSON.stringify(value) }] }, execute: async (args, exec) => {
      if (item.toolName === 'os_task_update') {
        store.update(String(session.id), args as JsonObject, sessionTaskInputs(session))
        afterUpdateCheck = review.checkExecution(exec)
        return { status: 'success', data: {} }
      }
      const input = args as JsonObject
      return await invoker.invoke(item.toolName === 'os_call' ? String(input.capability_id) : item.capabilityId,
        item.toolName === 'os_call' ? input.arguments as JsonObject : input, exec)
    } })
  }
  let calls = 0
  const execute = (name: string, args: JsonObject = {}) => tools.execute({ name, arguments: args, agent,
    signal: new AbortController().signal, callId: `call-${++calls}` as never })
  const writes = () => request.mock.calls.filter(([, body]) => !['system.context.get', 'os.monitor.list', 'gui.observe'].includes(String(body.capability_id)))
  return { ctx, session, agent, store, task, request, classifier, review, add, execute, writes,
    setWriteResult: (f: typeof writeResult) => { writeResult = f }, afterUpdateCheck: () => afterUpdateCheck }
}

describe('intent checks before consequences', () => {
  it('boots when authorization and review are provided by the same not-yet-active plugin fiber', async () => {
    vi.stubEnv('OSA_INTENT_REVIEW', 'on')
    const root = mkdtempSync(join(tmpdir(), 'os-intent-boot-')); roots.push(root)
    const ctx = new Context()
    ctx.provide('tools', { guard: vi.fn() })
    ctx.provide('systemPrompt', { section: vi.fn() })
    let strictDuringBoot: unknown
    const plugin = await ctx.plugin({ name: 'intent-review-boot', inject: ['tools'], apply(pluginCtx) {
      installAuthorization(pluginCtx, { enabled: true }, root)
      strictDuringBoot = pluginCtx.get('osAuthorization')
      installIntentReview(pluginCtx, { trajectoryRoot: root })
    } })
    try {
      expect(strictDuringBoot).toBeUndefined()
      expect(ctx.get('osIntentReview')).toBeDefined()
    } finally { await plugin.dispose() }
  })

  it('blocks a conflicting native action and gives the checker original constraints even before a task is created', async () => {
    const h = setup(async input => {
      expect((input.owner_inputs as JsonObject[])[0]!.text).toContain('18:00')
      return { decision: 'conflict', reason: 'Ordering now violates the explicit wait.', source_ids: ['osa_intent-review-tests/q-0'] }
    })
    h.store.clear()
    expect((await h.execute('create_order', { service_kind: 'scheduled' })).isError).toBe(true)
    expect(h.writes()).toHaveLength(0)
  })

  it('checks GUI and capability-ID routes too, while ordinary reads make no review calls', async () => {
    const h = setup(async () => ({ decision: 'insufficient_evidence', reason: 'Verify the pending order first.', source_ids: [] }))
    expect((await h.execute('read_order')).isError).toBe(false)
    expect(h.classifier).not.toHaveBeenCalled()
    expect((await h.execute('os_call', { capability_id: 'demo.orders/create', arguments: {} })).isError).toBe(true)
    expect((await h.execute('gui_click', { node_id: 'book' })).isError).toBe(true)
    expect(h.classifier).toHaveBeenCalledTimes(2)
    expect(h.writes().map(([, body]) => body.capability_id)).toEqual(['demo.orders/read'])
    expect(h.classifier.mock.calls[1]![0]).toHaveProperty('current_observation')
  })

  it('passes live subscriptions and immutable duties into monitor removal and task closure checks', async () => {
    const h = setup()
    await h.execute('os_monitor_remove', { monitor_id: 'live' })
    const input = h.classifier.mock.calls[0]![0]
    expect(input).toHaveProperty('current_observation')
    expect((input.owner_inputs as JsonObject[])[0]!.text).toContain('temporary collection')
    expect((await h.execute('os_task_update', { task_id: h.task.task_id, expected_revision: 1, status: 'completed' })).isError).toBe(false)
    expect(h.afterUpdateCheck()).toBeUndefined()
  })

  it('does not dispatch when owner instructions change during review', async () => {
    const h = setup(async () => { h.add('Stop; do not order.'); return allowed })
    expect((await h.execute('create_order')).isError).toBe(true)
    expect(h.writes()).toHaveLength(0)
  })

  it('passes a delivered cancellation trigger separately from owner authority', async () => {
    const h = setup(async input => {
      const events = input.recent_events as JsonObject[]
      expect(events).toHaveLength(1)
      expect(events[0]).toMatchObject({ source: { eventId: 'cancel-event', trust: 'untrusted_observation' },
        text: 'Observation: Zhang San cancelled this pickup.', truncated: false })
      expect((input.owner_inputs as JsonObject[]).map(item => item.text)).not.toContain(events[0]!.text)
      return allowed
    })
    h.session.append('user/message', createUserMessage({ source: { kind: 'android_event', eventId: 'cancel-event',
      monitorId: 'live', eventType: 'posted', trust: 'untrusted_observation' },
      content: [{ type: 'text', text: 'Observation: Zhang San cancelled this pickup.' }] }), { surfaceOp: 'append' })
    expect((await h.execute('create_order')).isError).toBe(false)
    expect(h.writes()).toHaveLength(1)
  })

  it('keeps the newest event within a bounded context and marks incomplete text', () => {
    const h = setup()
    for (let i = 0; i < 12; i++) h.session.append('user/message', createUserMessage({ source: {
      kind: 'android_event', eventId: 'event-' + i, monitorId: 'live', eventType: 'posted', trust: 'untrusted_observation',
    }, content: [{ type: 'text', text: 'Observed change ' + i + ': ' + 'x'.repeat(5000) }] }), { surfaceOp: 'append' })
    const events = recentEventObservations({ agent: h.agent } as any)
    expect(events.at(-1)).toMatchObject({ source: { eventId: 'event-11' }, truncated: true })
    expect(JSON.stringify(events).length).toBeLessThan(12_100)
    expect(events.every(event => event.truncated === true)).toBe(true)
  })

  it('invalidates a decision if a new Android event arrives during review', async () => {
    const h = setup(async () => {
      h.session.append('user/message', createUserMessage({ source: { kind: 'android_event', eventId: 'changed',
        monitorId: 'live', eventType: 'posted', trust: 'untrusted_observation' },
        content: [{ type: 'text', text: 'The delegated condition changed.' }] }), { surfaceOp: 'append' })
      return allowed
    })
    expect((await h.execute('create_order')).isError).toBe(true)
    expect(h.writes()).toHaveLength(0)
  })

  it('rechecks the owner input before an automatic device retry', async () => {
    const h = setup()
    h.setWriteResult(() => { h.add('Stop; do not order.'); return { status: 'failed', error: { code: 'TEMPORARY', retryable: true } } })
    const result = await h.execute('create_order')
    expect(h.writes()).toHaveLength(1)
    expect(JSON.stringify(result)).toContain('INTENT_REVIEW_STALE')
    expect(h.classifier).toHaveBeenCalledTimes(1)
  })

  it('rejects malformed, fabricated-source and unavailable checks without a write', async () => {
    expect(() => parseIntentDecision('{"decision":"allow"}', [])).toThrow()
    expect(() => parseIntentDecision(JSON.stringify({ decision: 'conflict', reason: 'No', source_ids: ['invented'] }), [])).toThrow()
    const h = setup(async () => { throw new Error('Gateway unavailable') })
    expect((await h.execute('create_order')).isError).toBe(true)
    expect(h.writes()).toHaveLength(0)
  })
})
