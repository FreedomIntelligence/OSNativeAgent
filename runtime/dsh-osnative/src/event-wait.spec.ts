import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { ToolRuntime, type ToolExecutionInput } from '@deepseek-ai/dsh-tools'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SessionTaskService } from './tasks.js'
import { OsTools } from './tools.js'
import { hasSuccessfulEventWait } from './event-wait.js'

const roots: string[] = []
const owner = 'osa_wait-test'
const now = Date.parse('2030-01-01T12:00:00Z')
afterEach(() => { for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true }) })

function fixture() {
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn() })
  ctx.provide('osSessions', { owns: (agent: { id?: string } | undefined) => agent?.id === owner })
  new ToolRuntime(ctx)
  const root = mkdtempSync(join(tmpdir(), 'osnative-wait-')); roots.push(root)
  const tasks = new SessionTaskService(ctx, root)
  const task = tasks.store.create(owner, 'create', { title: 'Observe an external change', summary: 'Await a real event', status: 'waiting' })
  tasks.activation.bind(owner, 'mon-1', [task.task_id])
  const live = [{ monitor_id: 'mon-1', enabled: true, source: 'time', filter: { deadline_at: now + 60_000 } }]
  const invoke = vi.fn(async (cap: string) => cap === 'os.monitor.list'
    ? { status: 'success', data: { monitors: live } }
    : { status: 'success', data: { time_locale: { time: new Date(now).toISOString() } } })
  ctx.provide('osInvoker', { invoke })
  new OsTools(ctx, {})
  const events = [{ type: 'assistant/message', data: { message: { content: [{ type: 'tool-call', name: 'os_wait_for_event' }] } } }] as SessionEvent[]
  const agent = { id: owner, session: { events, surface: { nodes: [] } } }
  const execute = (args: unknown) => ctx.tools.execute({ name: 'os_wait_for_event', arguments: args,
    agent, callId: 'wait', signal: new AbortController().signal } as unknown as ToolExecutionInput)
  return { ctx, task, tasks, live, invoke, agent, execute, args: { task_ids: [task.task_id], monitor_ids: ['mon-1'] } }
}

describe('verified future-event turn boundary', () => {
  it('concludes a successful tool execution while preserving the task and monitor binding', async () => {
    const f = fixture(); const result = await f.execute(f.args)
    expect(result).toMatchObject({ concludesTurn: true, value: { status: 'success', backend: 'OSNATIVE_EVENT_WAIT',
      data: { trigger_state: 'scheduled', responsibility_completed: false } } })
    expect(f.tasks.store.read(f.task.task_id).status).toBe('waiting')
    expect(f.tasks.activation.monitorTasks(owner, 'mon-1')).toEqual([f.task.task_id])
    expect(f.invoke.mock.calls.map(call => call[0])).toEqual(['os.monitor.list', 'system.context.get'])
  })

  it('refuses an active task, rather than using its subscription to skip available work', async () => {
    const f = fixture(); f.tasks.store.update(owner, { task_id: f.task.task_id, expected_revision: 1, status: 'active' })
    expect(await f.execute(f.args)).toMatchObject({ value: { error: { code: 'WAIT_TASK_NOT_READY' } } })
    expect(f.invoke).not.toHaveBeenCalled()
  })

  it('checkpoints an explicit active task and suspends in the same verified call', async () => {
    const f = fixture()
    f.tasks.store.update(owner, { task_id: f.task.task_id, expected_revision: 1, status: 'active', markdown: 'Keep this receipt ID.' })
    const updates = [{ task_id: f.task.task_id, expected_revision: 2, summary: 'Wait for the verified change; do not act early.' }]
    expect(await f.execute({ ...f.args, updates })).toMatchObject({ concludesTurn: true, value: { data: {
      updated_tasks: [{ task_id: f.task.task_id, revision: 3, status: 'waiting' }], responsibility_completed: false,
    } } })
    expect(f.tasks.store.read(f.task.task_id)).toMatchObject({ revision: 3, status: 'waiting', summary: updates[0]!.summary, markdown: 'Keep this receipt ID.' })
  })

  it('does not write proposed checkpoints when subscription verification fails', async () => {
    const f = fixture()
    f.tasks.store.update(owner, { task_id: f.task.task_id, expected_revision: 1, status: 'active' })
    f.live.splice(0)
    expect(await f.execute({ ...f.args, updates: [{ task_id: f.task.task_id, expected_revision: 2 }] }))
      .toMatchObject({ value: { error: { code: 'WAIT_COVERAGE_UNVERIFIED' } } })
    expect(f.tasks.store.read(f.task.task_id)).toMatchObject({ revision: 2, status: 'active' })
  })

  it('validates every revision again after Android verification without partially writing a batch', async () => {
    const f = fixture()
    const other = f.tasks.store.create(owner, 'second', { title: 'Second task', summary: 'Preserve this', status: 'waiting' })
    f.tasks.activation.bind(owner, 'mon-1', [f.task.task_id, other.task_id])
    const normal = f.invoke.getMockImplementation()!
    f.invoke.mockImplementation(async cap => {
      if (cap === 'system.context.get') f.tasks.store.update(owner, { task_id: other.task_id, expected_revision: 1, summary: 'Concurrent update' })
      return normal(cap)
    })
    expect(await f.execute({ ...f.args, task_ids: [f.task.task_id, other.task_id], updates: [
      { task_id: f.task.task_id, expected_revision: 1, summary: 'Must not persist' },
      { task_id: other.task_id, expected_revision: 1, summary: 'Must not overwrite' },
    ] })).toMatchObject({ value: { error: { code: 'TASK_REVISION_CONFLICT' } } })
    expect(f.tasks.store.read(f.task.task_id)).toMatchObject({ revision: 1, summary: f.task.summary })
    expect(f.tasks.store.read(other.task_id).summary).toBe('Concurrent update')
  })

  it('rejects unresolved questions and duplicate or unrelated checkpoint targets', async () => {
    const f = fixture()
    const patch = { task_id: f.task.task_id, expected_revision: 1 }
    expect(await f.execute({ ...f.args, updates: [patch, patch] })).toMatchObject({ value: { error: { code: 'INVALID_ARGUMENTS' } } })
    expect(await f.execute({ ...f.args, updates: [{ ...patch, task_id: 'other' }] })).toMatchObject({ value: { error: { code: 'INVALID_ARGUMENTS' } } })
    f.tasks.store.update(owner, { ...patch, status: 'needs_input' })
    expect(await f.execute({ ...f.args, updates: [{ ...patch, expected_revision: 2 }] })).toMatchObject({ value: { error: { code: 'WAIT_TASK_NOT_READY' } } })
    expect(f.invoke).not.toHaveBeenCalled()
  })

  it('checks supplied responsibilities without blocking on unrelated unmonitored or active tasks', async () => {
    const f = fixture()
    const other = f.tasks.store.create(owner, 'other', { title: 'Another responsibility', summary: 'Coverage unavailable', status: 'waiting' })
    f.tasks.store.create(owner, 'active', { title: 'Independent working record', summary: 'Another task', status: 'active' })
    expect(await f.execute(f.args)).toMatchObject({ concludesTurn: true })
    expect(await f.execute({ ...f.args, task_ids: [f.task.task_id, other.task_id] })).toMatchObject({ value: { error: { code: 'WAIT_COVERAGE_UNVERIFIED' } } })
    f.tasks.activation.bind(owner, 'mon-1', [f.task.task_id, other.task_id])
    expect(await f.execute({ ...f.args, task_ids: [f.task.task_id, other.task_id] })).toMatchObject({ concludesTurn: true })
  })

  it('preserves all alternative task subscriptions, including a different App and an unbound watch', async () => {
    const f = fixture()
    f.tasks.activation.bind(owner, 'mon-other-source', [f.task.task_id])
    expect(await f.execute(f.args)).toMatchObject({ concludesTurn: true, value: { data: {
      wake_scope_unchanged: true, subscription_presence_verified: true, observation_completeness_verified: false,
    } } })
    const event = { session_id: owner, event_id: 'different-channel', monitor_id: 'mon-other-source',
      source: 'notification', package: 'org.example.messenger', observation: { text: 'A relevant external change', post_time: now } }
    expect(f.tasks.activation.inspect(event)).toEqual({ taskIds: [f.task.task_id] })
    expect(f.tasks.activation.inspect({ ...event, monitor_id: 'legacy-unbound' }).skip).toBeUndefined()
    expect(f.invoke.mock.calls.every(call => ['os.monitor.list', 'system.context.get'].includes(call[0]))).toBe(true)
  })

  it('cannot hide another subscription failure behind the supplied successful monitor', async () => {
    const f = fixture()
    f.agent.session.events.unshift(...[
      { type: 'turn/start', data: { turn: 1 } },
      { type: 'tool/call', data: { name: 'os_monitor_register', callId: 'missing-channel' } },
      { type: 'tool/result', data: { message: { content: [{ type: 'tool-result', toolCallId: 'missing-channel',
        content: [{ type: 'text', text: '{"status":"failed"}' }] }] } } },
    ] as SessionEvent[])
    const rejected = await f.execute(f.args)
    expect(rejected).not.toHaveProperty('concludesTurn')
    expect(rejected).toMatchObject({ value: { error: { code: 'WAIT_MONITOR_RECONCILIATION_REQUIRED' } } })
    f.agent.session.events.push({ type: 'user/message', data: { source: { kind: 'android_monitor_recovery' } } } as SessionEvent)
    expect(await f.execute(f.args)).toMatchObject({ concludesTurn: true })
  })

  it('does not establish a wait after cancellation', async () => {
    const f = fixture()
    expect(await f.ctx.tools.execute({ name: 'os_wait_for_event', arguments: f.args, agent: f.agent,
      callId: 'cancelled-wait', signal: AbortSignal.abort() } as unknown as ToolExecutionInput)).not.toHaveProperty('concludesTurn')
  })

  it('does not conclude after a consumed, missing, past or foreign monitor', async () => {
    const f = fixture(); f.live[0]!.filter.deadline_at = now - 1
    expect(await f.execute(f.args)).not.toHaveProperty('concludesTurn')
    f.live.splice(0)
    expect(await f.execute(f.args)).toMatchObject({ value: { error: { code: 'WAIT_COVERAGE_UNVERIFIED' } } })
    expect(await f.execute({ ...f.args, monitor_ids: ['foreign'] })).not.toHaveProperty('concludesTurn')
  })

  it('requires a verified clock and treats waiting as the last call of its response', async () => {
    const f = fixture(); f.invoke.mockImplementation(async () => ({ status: 'failed', data: {} }) as never)
    expect(await f.execute(f.args)).not.toHaveProperty('concludesTurn')
    const content = (f.agent.session.events[0] as any).data.message.content
    content.push({ type: 'tool-call', name: 'some_action' })
    expect(await f.execute(f.args)).toMatchObject({ value: { error: { code: 'WAIT_MUST_BE_LAST_CALL' } } })
  })

  it('may follow the task update in the same response once that call has returned', async () => {
    const f = fixture()
    const content = (f.agent.session.events[0] as any).data.message.content
    content.unshift({ type: 'tool-call', id: 'update-1', name: 'os_task_update' })
    expect(await f.execute(f.args)).toMatchObject({ value: { error: { code: 'WAIT_MUST_BE_LAST_CALL' } } })
    f.agent.session.events.push({ type: 'tool/result', data: { message: { content: [{ type: 'tool-result', toolCallId: 'update-1', content: [] }] } } } as never)
    expect(await f.execute(f.args)).toMatchObject({ concludesTurn: true })
  })

  it('recognizes only the successful runtime wait receipt from the current turn', () => {
    const result = (status: string) => ({ type: 'tool/result', data: { message: { content: [{ type: 'tool-result',
      toolCallId: 'wait', content: [{ type: 'text', text: JSON.stringify({ status, backend: 'OSNATIVE_EVENT_WAIT', data: { turn_concluded: true } }) }] }] } } })
    const start = { type: 'turn/start', data: { turn: 1 } }
    const call = { type: 'tool/call', data: { name: 'os_wait_for_event', callId: 'wait' } }
    expect(hasSuccessfulEventWait([start, call, result('failed')] as SessionEvent[], 1)).toBe(false)
    expect(hasSuccessfulEventWait([start, call, result('success')] as SessionEvent[], 1)).toBe(true)
    expect(hasSuccessfulEventWait([start, call, result('success'), { type: 'turn/start', data: { turn: 2 } }] as SessionEvent[], 2)).toBe(false)
  })
})
