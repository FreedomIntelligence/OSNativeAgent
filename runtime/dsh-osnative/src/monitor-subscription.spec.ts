import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime, type ToolExecutionInput } from '@deepseek-ai/dsh-tools'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SessionTaskService } from './tasks.js'
import { OsTools } from './tools.js'
import type { JsonObject } from './wire.js'

const roots: string[] = []
const owner = 'osa_subscription-test'
afterEach(() => roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })))

function fixture() {
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn() })
  ctx.provide('osSessions', { owns: () => true })
  new ToolRuntime(ctx)
  const root = mkdtempSync(join(tmpdir(), 'subscription-')); roots.push(root)
  const tasks = new SessionTaskService(ctx, root)
  const task = tasks.store.create(owner, 'create', { title: 'Future observation', summary: 'Await changes', status: 'waiting' })
  const args: JsonObject = { source: 'notification', event_type: 'changed', package_name: 'org.example.source', filter: {}, one_shot: false }
  const live: JsonObject[] = [{ ...args, monitor_id: 'existing', enabled: true, last_hit_at: '2030-01-01T12:00:00Z' }]
  tasks.activation.bind(owner, 'existing', [task.task_id])
  let created = 0
  const invoke = vi.fn(async (cap: string, input: JsonObject): Promise<JsonObject> => {
    if (cap === 'os.monitor.list') return { status: 'success', data: { monitors: structuredClone(live) } }
    if (cap === 'os.monitor.register') {
      const monitor = { ...input, monitor_id: `new-${++created}`, enabled: true }; live.push(monitor)
      return { status: 'success', data: monitor }
    }
    const index = live.findIndex(monitor => monitor.monitor_id === input.monitor_id)
    if (index >= 0) live.splice(index, 1)
    return { status: 'success', data: { removed: index >= 0 } }
  })
  ctx.provide('osInvoker', { invoke })
  new OsTools(ctx, {})
  const register = (overrides: JsonObject = {}) => ctx.tools.execute({ name: 'os_monitor_register',
    arguments: { ...args, task_ids: [task.task_id], ...overrides }, agent: { id: owner },
    callId: `register-${invoke.mock.calls.length}`, signal: new AbortController().signal } as unknown as ToolExecutionInput)
  return { ctx, tasks, task, args, live, invoke, register }
}

describe('task-bound monitor reconciliation', () => {
  it('rejects wrong-source filter fields before dispatch and accepts the explicitly corrected registration', async () => {
    const f = fixture()
    expect(await f.register({ filter: { package: 'org.example.source' } })).toMatchObject({
      value: { error: { code: 'INVALID_ARGUMENTS', message: expect.stringContaining('top-level package_name') } },
    })
    expect(f.invoke).not.toHaveBeenCalled()
    expect(f.live).toHaveLength(1)
    expect(await f.register({ filter: {} })).toMatchObject({ value: { status: 'success', data: { reused: true } } })
  })
  it('reuses an identical persistent subscription even after a prior hit', async () => {
    const f = fixture()
    expect(await f.register()).toMatchObject({ value: { status: 'success', data: { monitor_id: 'existing', reused: true } } })
    expect(f.invoke.mock.calls.map(call => call[0])).toEqual(['os.monitor.list'])
    expect(f.live).toHaveLength(1)
  })

  it('keeps different sources and task bindings independent', async () => {
    const f = fixture()
    await f.register({ package_name: 'org.example.other' })
    const other = f.tasks.store.create(owner, 'other', { title: 'Separate work', summary: 'Await another event', status: 'waiting' })
    await f.register({ task_ids: [other.task_id] })
    expect(f.live).toHaveLength(3)
    expect(f.tasks.activation.monitorTasks(owner, 'existing')).toEqual([f.task.task_id])
    expect(f.tasks.activation.monitorTasks(owner, 'new-2')).toEqual([other.task_id])
  })

  it('establishes changed coverage before removing only the explicitly replaced monitor', async () => {
    const f = fixture()
    expect(await f.register({ package_name: 'org.example.other', replace_monitor_id: 'existing' }))
      .toMatchObject({ value: { status: 'success', data: { monitor_id: 'new-1' } } })
    expect(f.invoke.mock.calls.map(call => call[0])).toEqual(['os.monitor.list', 'os.monitor.register', 'os.monitor.remove'])
    expect(f.invoke.mock.calls[1]![1]).not.toHaveProperty('replace_monitor_id')
    expect(f.invoke.mock.calls[1]![1]).not.toHaveProperty('task_ids')
    expect(f.live.map(monitor => monitor.monitor_id)).toEqual(['new-1'])
  })

  it('rejects replacement that would discard another task\'s coverage', async () => {
    const f = fixture()
    const other = f.tasks.store.create(owner, 'other', { title: 'Independent', summary: 'Await change', status: 'waiting' })
    expect(await f.register({ task_ids: [other.task_id], replace_monitor_id: 'existing' }))
      .toMatchObject({ value: { error: { code: 'INVALID_MONITOR_REPLACEMENT' } } })
    expect(f.live).toHaveLength(1)
    expect(f.invoke.mock.calls.map(call => call[0])).toEqual(['os.monitor.list'])
  })

  it('does not blindly register another monitor after an unreadable monitor list', async () => {
    const f = fixture()
    f.invoke.mockResolvedValueOnce({ status: 'failed' })
    expect(await f.register()).toMatchObject({ value: { error: { code: 'MONITOR_READBACK_FAILED' } } })
    expect(f.invoke.mock.calls).toHaveLength(1)
  })

  it('keeps both actual subscriptions and reports a failed old-monitor cleanup', async () => {
    const f = fixture(), original = f.invoke.getMockImplementation()!
    f.invoke.mockImplementation(async (cap, args) => cap === 'os.monitor.remove' ? { status: 'failed' } : original(cap, args))
    expect(await f.register({ package_name: 'org.example.other', replace_monitor_id: 'existing' }))
      .toMatchObject({ value: { error: { code: 'MONITOR_REPLACEMENT_INCOMPLETE' } } })
    expect(f.live).toHaveLength(2)
    expect(f.tasks.activation.monitorTasks(owner, 'new-1')).toEqual([f.task.task_id])
  })

  it('reconciles an old one-shot consumed during replacement using a fresh OS read', async () => {
    const f = fixture(), original = f.invoke.getMockImplementation()!
    f.invoke.mockImplementation(async (cap, args) => {
      if (cap === 'os.monitor.remove') {
        f.live.splice(f.live.findIndex(monitor => monitor.monitor_id === args.monitor_id), 1)
        return { status: 'success', data: { removed: false } }
      }
      return original(cap, args)
    })
    expect(await f.register({ package_name: 'org.example.other', replace_monitor_id: 'existing' }))
      .toMatchObject({ value: { status: 'success' } })
    expect(f.invoke.mock.calls.at(-1)![0]).toBe('os.monitor.list')
    expect(f.live.map(monitor => monitor.monitor_id)).toEqual(['new-1'])
  })
})
