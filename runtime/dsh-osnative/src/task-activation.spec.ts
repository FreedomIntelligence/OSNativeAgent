import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { TaskActivationStore } from './task-activation.js'
import { SessionTaskStore } from './tasks.js'
import type { JsonObject } from './wire.js'

const roots: string[] = []
afterEach(() => roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })))
function setup() {
  const root = mkdtempSync(join(tmpdir(), 'task-activation-')); roots.push(root)
  const tasks = new SessionTaskStore(root)
  const task = tasks.create('osa_test-owner', 'create', { title: 'Lock', summary: 'Wait for lock change', markdown: 'Observe lock', status: 'waiting' })
  const path = join(root, 'current', 'activation.json')
  const activation = new TaskActivationStore(path, () => tasks.list(true))
  activation.bind('osa_test-owner', 'monitor-1', [task.task_id])
  const event: JsonObject = { session_id: 'osa_test-owner', event_id: 'event-1', monitor_id: 'monitor-1', source: 'notification',
    package: 'home', observation: { entity_id: 'lock-1', resource_version: 1, post_time: 100, text: 'Locked' } }
  const process = () => { activation.stage(event, [task.task_id]); activation.accepted(event); activation.finished('osa_test-owner', ['event-1'], true) }
  return { tasks, task, path, activation, event, process }
}
describe('task event admission before Session restoration', () => {
  it('persists ownership and separates staged, delivered and successfully processed events across restart', () => {
    const { tasks, task, path, activation, event } = setup()
    activation.stage(event, [task.task_id])
    const restored = new TaskActivationStore(path, () => tasks.list(true))
    expect(restored.inspect(event)).toEqual({ taskIds: [task.task_id] })
    restored.accepted(event)
    expect(restored.inspect(event).skip).toBe('duplicate_delivery')
    expect(restored.inspect({ ...event, event_id: 'event-2' }).skip).toBeUndefined()
    restored.finished('osa_test-owner', ['event-1'], true)
    expect(new TaskActivationStore(path, () => tasks.list(true)).inspect({ ...event, event_id: 'event-2' }).skip).toBe('unchanged_observation')
  })
  it('does not lose retries after failed work or a changed task revision', () => {
    const { tasks, task, activation, event, process } = setup(); process()
    activation.finished('osa_test-owner', ['event-1'], false)
    expect(activation.inspect({ ...event, event_id: 'retry' }).skip).toBeUndefined()
    activation.finished('osa_test-owner', ['event-1'], true)
    tasks.update('osa_test-owner', { task_id: task.task_id, expected_revision: 1, summary: 'Changed user condition' })
    expect(activation.inspect({ ...event, event_id: 'revised' }).skip).toBeUndefined()
  })
  it('suppresses closed-task events but preserves a shared monitor until its last task closes', () => {
    const { tasks, task, activation, event } = setup()
    const second = tasks.create('osa_test-owner', 'second', { title: 'Lamp', summary: 'Wait', markdown: 'Observe', status: 'waiting' })
    activation.bind('osa_test-owner', 'monitor-1', [task.task_id, second.task_id])
    tasks.update('osa_test-owner', { task_id: task.task_id, expected_revision: 1, status: 'cancelled' })
    expect(activation.orphanedMonitors('osa_test-owner')).toEqual([])
    expect(activation.inspect(event)).toEqual({ taskIds: [second.task_id] })
    tasks.update('osa_test-owner', { task_id: second.task_id, expected_revision: 1, status: 'completed' })
    expect(activation.orphanedMonitors('osa_test-owner')).toEqual(['monitor-1'])
    expect(activation.inspect(event).skip).toBe('closed_tasks')
  })
  it('ignores late events from explicitly removed monitors', () => {
    const { activation, event } = setup(); activation.forget('osa_test-owner', 'monitor-1')
    expect(activation.inspect(event).skip).toBe('removed_monitors')
  })
  it('deduplicates versioned reposts but preserves new identical messages, new object versions and deadlines', () => {
    const { activation, event, process } = setup(); process()
    expect(activation.inspect({ ...event, event_id: 'repost', observation: { ...event.observation as JsonObject, post_time: 200 } }).skip).toBe('unchanged_observation')
    expect(activation.inspect({ ...event, event_id: 'changed', observation: { ...event.observation as JsonObject, resource_version: 2 } }).skip).toBeUndefined()
    expect(activation.inspect({ ...event, event_id: 'time', source: 'time' }).skip).toBeUndefined()
    const message = { ...event, event_id: 'message', observation: { text: 'hello', post_time: 200 } }
    activation.stage(message, activation.inspect(message).taskIds); activation.accepted(message); activation.finished('osa_test-owner', ['message'], true)
    expect(activation.inspect({ ...message, event_id: 'message-2', observation: { text: 'hello', post_time: 300 } }).skip).toBeUndefined()
  })
  it('keeps legacy watches and requires an unambiguous workspace task for registrations', () => {
    const { tasks, task, activation, event } = setup()
    expect(activation.inspect({ ...event, monitor_id: 'legacy' }).skip).toBeUndefined()
    expect(activation.registrationTasks('osa_test-owner', undefined)).toEqual([task.task_id])
    tasks.create('osa_test-owner', 'second', { title: 'Second', summary: 'Waiting', markdown: 'Observe' })
    expect(() => activation.registrationTasks('osa_test-owner', undefined)).toThrow(/task_ids/)
    expect(activation.registrationTasks('osa_other-owner', [task.task_id])).toEqual([task.task_id])
    expect(() => activation.registrationTasks('osa_other-owner', ['task_missing'])).toThrow(/workspace/)
  })

  it('admits subscriptions created in another Session and closes all of a task\'s unshared monitors', () => {
    const { tasks, task, activation, event } = setup()
    const other = 'osa_other-owner'
    activation.bind(other, 'monitor-other', activation.registrationTasks(other, [task.task_id]))
    const foreignEvent = { ...event, session_id: other, monitor_id: 'monitor-other' }
    expect(activation.inspect(foreignEvent)).toEqual({ taskIds: [task.task_id] })
    const second = tasks.create(other, 'second', { title: 'Separate task', summary: 'Keep waiting', status: 'waiting' })
    activation.bind(other, 'shared-monitor', [task.task_id, second.task_id])
    tasks.update(other, { task_id: task.task_id, expected_revision: 1, status: 'cancelled' })
    expect(activation.closedTaskMonitors(task.task_id)).toEqual([
      { monitor_id: 'monitor-1', session_id: 'osa_test-owner' },
      { monitor_id: 'monitor-other', session_id: other },
    ])
    expect(activation.inspect(event).skip).toBe('closed_tasks')
    expect(activation.inspect(foreignEvent).skip).toBe('closed_tasks')
    expect(activation.inspect({ ...foreignEvent, monitor_id: 'shared-monitor' }).taskIds).toEqual([second.task_id])
    expect(() => activation.registrationTasks(other, [task.task_id])).toThrow(/open tasks/)
  })
})

it('acknowledges a cancelled-task event durably without constructing or resuming an Agent', async () => {
  const { QuerySessionService } = await import('./sessions.js')
  const { vi } = await import('vitest')
  const { tasks, task, activation, event } = setup()
  tasks.update('osa_test-owner', { task_id: task.task_id, expected_revision: 1, status: 'cancelled' })
  const agentFor = vi.fn(() => { throw new Error('must not restore history') })
  const reply = vi.fn(async () => undefined)
  const service = Object.assign(Object.create(QuerySessionService.prototype), {
    ctx: { osTasks: { activation } }, config: {}, assistantRouter: { touch: vi.fn() }, agentFor, reply,
  }) as { acceptEvent(frame: unknown): Promise<void> }
  await service.acceptEvent({ body: { ...event, event_type: 'changed', summary: 'Lock changed' } })
  expect(agentFor).not.toHaveBeenCalled()
  expect(reply).toHaveBeenCalledWith('session.event.ack', expect.anything(), expect.objectContaining({ accepted: true, durable: true, skipped: 'closed_tasks' }))
})
