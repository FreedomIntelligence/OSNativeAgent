import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime, type ToolExecutionInput } from '@deepseek-ai/dsh-tools'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SessionTaskService } from './tasks.js'
import { OsTools } from './tools.js'
import { QuerySessionService } from './sessions.js'
import type { JsonObject } from './wire.js'

const roots: string[] = [], owner = 'osa_rolling-pipeline'
afterEach(() => roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })))
function fixture() {
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn() })
  ctx.provide('osSessions', { owns: () => true })
  new ToolRuntime(ctx)
  const root = mkdtempSync(join(tmpdir(), 'rolling-activation-')); roots.push(root)
  const tasks = new SessionTaskService(ctx, root, 'rolling')
  const task = tasks.store.create(owner, 'create', { title: 'Observe a parcel', summary: 'Notify when delivered', status: 'waiting' })
  const live: JsonObject[] = [], observation = { status: 'moving' }
  let now = Date.parse('2030-01-01T23:59:00+08:00'), created = 0
  const invoke = vi.fn(async (cap: string, args: JsonObject): Promise<JsonObject> => {
    if (cap === 'public.parcel/read') return { status: 'success', data: { ...observation } }
    if (cap === 'system.context.get') return { status: 'success', data: { time_locale: { time: new Date(now).toISOString() } } }
    if (cap === 'os.monitor.list') return { status: 'success', data: { monitors: structuredClone(live) } }
    if (cap === 'os.monitor.register') {
      const monitor = { ...args, monitor_id: `mon-${++created}`, enabled: true }; live.push(monitor)
      return { status: 'success', data: monitor }
    }
    throw new Error(`Unexpected capability ${cap}`)
  })
  ctx.provide('osInvoker', { invoke })
  ctx.provide('osCapabilities', { status: () => ({ ready: true }), list: () => ['public.parcel/read', 'system.context.get'].map(capabilityId => ({
    capabilityId, sideEffect: 'none', backend: 'ANDROID_SYSTEM', requiresUserPresence: false,
  })) })
  new OsTools(ctx, {})
  const agent: any = { id: owner, session: { events: [], surface: { nodes: [] } } }
  const mark = vi.fn(), reply = vi.fn(), deliver = vi.fn()
  ctx.provide('osTrajectory', { activation: mark })
  ctx.provide('osToolDisclosure', { prepare: vi.fn() })
  const service = Object.assign(Object.create(QuerySessionService.prototype), {
    ctx, config: {}, assistantRouter: { touch: vi.fn() }, agentFor: async () => ({ agent }),
    getNotificationTriage: () => ({ decide: async (_body: unknown, execute: string[]) => ({ execute }) }),
    harness: { flush: vi.fn() }, deliver, reply,
  })
  const args: JsonObject = { source: 'time', event_type: 'deadline_reached', task_ids: [task.task_id],
    filter: { deadline_at: now + 60_000 }, rolling_poll: { capability_id: 'public.parcel/read', arguments: {}, interval_ms: 60_000 } }
  const register = async (overrides: JsonObject = {}) => {
    const input = JSON.parse(JSON.stringify({ ...args, filter: { deadline_at: now + 60_000 }, ...overrides }))
    const result = await ctx.tools.execute({ name: 'os_monitor_register', arguments: input,
      agent, callId: `register-${created}`, signal: new AbortController().signal } as unknown as ToolExecutionInput)
    expect(result).toMatchObject({ value: { status: 'success' } })
    return String((result.value as any).data.monitor_id)
  }
  const fire = async (monitorId: string) => {
    now += 60_000
    live.splice(live.findIndex(item => item.monitor_id === monitorId), 1)
    const body = { event_id: `event-${now}`, session_id: owner, monitor_id: monitorId, source: 'time',
      event_type: 'deadline_reached', summary: 'The model-scheduled checkpoint was reached' }
    await Reflect.get(QuerySessionService.prototype, 'acceptEvent').call(service, { body })
    expect(reply.mock.calls.at(-1)?.[2]).toMatchObject({ accepted: true })
    return body
  }
  return { ctx, tasks, task, observation, invoke, live, mark, reply, deliver, register, fire }
}

describe('rolling event admission through real tool/runtime services', () => {
  it('preserves two model checkpoints, rearms across midnight without a model turn, then wakes on change', async () => {
    const f = fixture()
    for (let i = 0; i < 2; i++) await f.fire(await f.register())
    expect(f.deliver).toHaveBeenCalledTimes(2)
    const third = await f.register(); f.invoke.mockClear()
    const raw = await f.fire(third)
    expect(f.deliver).toHaveBeenCalledTimes(2)
    expect(f.invoke.mock.calls.map(call => call[0])).toEqual([
      'public.parcel/read', 'system.context.get', 'public.parcel/read', 'os.monitor.list', 'os.monitor.register',
    ])
    const nativeArgs = f.invoke.mock.calls.at(-1)![1]
    expect(nativeArgs).toMatchObject({ one_shot: true, filter: { deadline_at: Date.parse('2030-01-02T00:03:00+08:00') } })
    expect(nativeArgs).not.toHaveProperty('rolling_poll')
    expect(f.mark).toHaveBeenCalledWith(raw, expect.objectContaining({ stage: 'suppressed',
      reason: 'rolling_unchanged_poll', public_observation: { status: 'moving' }, next_monitor_id: 'mon-4' }))
    f.observation.status = 'delivered'
    await f.fire('mon-4')
    expect(f.deliver).toHaveBeenCalledTimes(3)
    expect(JSON.stringify(f.deliver.mock.calls.at(-1))).toContain('poll_state_changed')
    expect(f.live).toHaveLength(0)
  })

  it('keeps an ordinary reminder and fails open when polling would outlive its expiry', async () => {
    const f = fixture()
    await f.fire(await f.register({ rolling_poll: undefined as never }))
    expect(f.deliver).toHaveBeenCalledTimes(1)
    const expiry = Date.parse('2030-01-02T00:03:30+08:00')
    for (let i = 0; i < 3; i++) await f.fire(await f.register({ expires_at: expiry }))
    expect(f.deliver).toHaveBeenCalledTimes(4)
    expect(f.mark.mock.calls.some(([, row]) => row.reason === 'poll_rearm_failed')).toBe(true)
    expect(f.live).toHaveLength(0)
  })

  it('does not reuse a rolling poll as an ordinary reminder at the same time', async () => {
    const f = fixture()
    const poll = await f.register()
    const reminder = await f.register({ rolling_poll: undefined as never, one_shot: true })
    expect(reminder).not.toBe(poll)
    expect(f.tasks.rolling.plan(poll)).toMatchObject({ interval_ms: 60_000 })
    expect(f.tasks.rolling.plan(reminder)).toBeUndefined()
    await f.fire(reminder)
    expect(f.deliver).toHaveBeenCalledTimes(1)
  })
})
