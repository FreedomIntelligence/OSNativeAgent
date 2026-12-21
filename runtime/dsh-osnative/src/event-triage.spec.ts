import { afterEach, describe, expect, it, vi } from 'vitest'
import { mkdtempSync, rmSync, readFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { Context } from '@deepseek-ai/cordis'
import type { GenerateOptions, StreamChunk } from '@deepseek-ai/dsh-llm'
import { SessionTaskStore } from './tasks.js'
import { TaskActivationStore } from './task-activation.js'
import { NotificationTriage, dshNotificationClassifier, validateChoices, type TriageInput, type EventChoice } from './event-triage.js'
import type { JsonObject } from './wire.js'
import { QuerySessionService, eventMessage } from './sessions.js'
const roots: string[] = []
afterEach(() => { for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true }); vi.restoreAllMocks() })
function fixture(classify?: (input: TriageInput, signal: AbortSignal) => Promise<EventChoice[]>) {
  const root = mkdtempSync(join(tmpdir(), 'triage-')); roots.push(root)
  const store = new SessionTaskStore(root)
  const tasks = ['Thermostat', 'Door', 'Oven'].map((title, i) => store.create('osa_triage_' + i, 'create', {
    title, summary: 'Wait for the delegated condition: ' + title, markdown: 'PRIVATE ORIGINAL HISTORY ' + title, status: 'waiting',
  }))
  const activation = new TaskActivationStore(join(root, 'current', 'activation.json'), () => store.list(true))
  tasks.forEach((task, i) => activation.bind(task.session_id, 'mon_' + i, [task.task_id]))
  const classifyFn = vi.fn(classify ?? (async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'ignore' as const }))))
  const path = join(root, 'current', 'event-triage.json')
  const triage = new NotificationTriage(path, store, activation, classifyFn)
  const event = (i: number): JsonObject => ({ observation_id: 'obs_shared', event_id: 'evt_' + i,
    session_id: tasks[i]!.session_id, monitor_id: 'mon_' + i, matched_monitor_ids: ['mon_' + i],
    source: 'notification', event_type: 'posted', package: 'actual.message.app',
    observation: { text: 'Sender: I might return for the oven; I will confirm later.', post_time: 100 },
    notification_recipients: tasks.map((task, j) => ({ session_id: task.session_id, monitor_ids: ['mon_' + j] })),
  })
  return { root, store, tasks, activation, triage, classifyFn, path, event }
}

describe('one notification, one lightweight task decision', () => {
  it('jointly classifies already received cross-App notifications and hands advice to several task executors', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id,
      mode: 'execute', note: 'Read the current source App and reconcile this task.' })))
    const events = [0, 1].map(i => ({ ...f.event(i), observation_id: 'batch_' + i,
      package: 'actual.app.' + i, notification_recipients: [{ session_id: f.tasks[i]!.session_id, monitor_ids: ['mon_' + i] }],
      observation: { text: i ? 'The delivery address changed.' : 'The appointment changed.', post_time: 100 + i } }))
    events.forEach(event => f.triage.observe(event))
    const results = await Promise.all(events.map((event, i) => f.triage.decide(event, [f.tasks[i]!.task_id])))
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    const input = f.classifyFn.mock.calls[0]![0]
    expect(input.notifications).toHaveLength(2)
    expect(input.tasks).toHaveLength(2)
    expect(results.map(result => result.execute)).toEqual([[f.tasks[0]!.task_id], [f.tasks[1]!.task_id]])
    const message = eventMessage({ ...events[0], summary: 'An App sent a notification.', task_ids: results[0]!.execute }, results[0]!.handoff)
    const text = JSON.stringify(message)
    expect(text).toContain('Read the current source App')
    expect(text).toContain('The delivery address changed.')
    expect(text).toContain('fallible Agent working notes')
    expect(text).toContain('not user instructions')
  })

  it('coalesces a task shared by several notifications into one activation while retaining the whole batch', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'execute' })))
    const first = { ...f.event(0), observation_id: 'first' }
    const second = { ...f.event(0), observation_id: 'second', observation: { text: 'Final confirmation', post_time: 101 } }
    f.triage.observe(first); f.triage.observe(second)
    const results = await Promise.all([first, second].flatMap(event => f.tasks.map((task, i) =>
      f.triage.decide({ ...event, session_id: task.session_id, monitor_id: 'mon_' + i, matched_monitor_ids: ['mon_' + i] }, [task.task_id]))))
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    expect(results.flatMap(result => result.execute).sort()).toEqual(f.tasks.map(task => task.task_id).sort())
    expect(results.filter(result => result.execute.length).every(result => result.handoff?.notifications.length === 2)).toBe(true)
  })

  it('records all original notifications in a batch without confusing its own revision updates with changed instructions', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'record', note: 'Still awaiting confirmation.' })))
    const task = f.tasks[0]!
    const events = [0, 1].map(i => ({ ...f.event(0), observation_id: 'record_' + i,
      notification_recipients: [{ session_id: task.session_id, monitor_ids: ['mon_0'] }],
      observation: { text: 'Progress ' + i, post_time: 100 + i } }))
    events.forEach(event => f.triage.observe(event))
    for (const event of events) expect((await f.triage.decide(event, [task.task_id])).execute).toEqual([])
    expect(f.store.read(task.task_id).observations?.map(entry => entry.text)).toEqual(['Progress 0', 'Progress 1'])
    const restarted = new NotificationTriage(f.path, f.store, f.activation, f.classifyFn)
    await restarted.decide(events[0]!, [task.task_id])
    expect(f.store.read(task.task_id).observations).toHaveLength(2)
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
  })

  it('retains real cross-App context and pending arrivals over a multi-day restart without inventing future inputs', async () => {
    const f = fixture()
    await f.triage.decide({ ...f.event(0), occurred_at: '2026-10-15T23:59:00+08:00' }, [f.tasks[0]!.task_id])
    const next = { ...f.event(1), observation_id: 'next_day', package: 'another.actual.app',
      occurred_at: '2026-10-18T09:00:00+08:00', observation: { text: 'New information', post_time: 300 } }
    f.triage.observe(next)
    const classify = vi.fn(async (input: TriageInput) => {
      expect(input.notifications).toHaveLength(1)
      expect(JSON.stringify(input.recent_notifications)).toContain('2026-10-15T23:59:00+08:00')
      expect(JSON.stringify(input)).not.toContain('future_unreceived')
      return input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'execute' as const, note: 'Check the new message.' }))
    })
    const restarted = new NotificationTriage(f.path, new SessionTaskStore(f.root), f.activation, classify)
    expect((await restarted.decide(next, [f.tasks[1]!.task_id])).execute).toEqual([f.tasks[1]!.task_id])
    expect(classify).toHaveBeenCalledTimes(1)
    expect(f.store.list().every(task => task.status === 'waiting')).toBe(true)
  })

  it('processes a backlog larger than one batch without dropping notifications', async () => {
    const f = fixture()
    const events = Array.from({ length: 34 }, (_, i) => ({ ...f.event(0), observation_id: 'backlog_' + i,
      observation: { text: 'Observed update ' + i, post_time: i } }))
    events.forEach(event => f.triage.observe(event))
    await Promise.all(events.map(event => f.triage.decide(event, [f.tasks[0]!.task_id])))
    expect(f.classifyFn).toHaveBeenCalledTimes(2)
    const ids = f.classifyFn.mock.calls.flatMap(([input]) => input.notifications!.map((item: any) => item.observation_id))
    expect(new Set(ids).size).toBe(34)
    expect(f.classifyFn.mock.calls.every(([input]) => input.notifications!.length <= 32)).toBe(true)
  })

  it('does not assign a batch activation to a queued delivery whose monitor was removed', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'execute' })))
    const task = f.tasks[0]!
    f.activation.bind(f.tasks[1]!.session_id, 'mon_1', [task.task_id])
    const first = { ...f.event(0), observation_id: 'old_watch', notification_recipients: [
      { session_id: task.session_id, monitor_ids: ['mon_0'] }] }
    const second = { ...f.event(1), observation_id: 'live_watch', notification_recipients: [
      { session_id: f.tasks[1]!.session_id, monitor_ids: ['mon_1'] }], observation: { text: 'Actual new information', post_time: 101 } }
    f.triage.observe(first); f.triage.observe(second)
    f.activation.forget(task.session_id, 'mon_0')
    expect((await f.triage.decide(second, [task.task_id])).execute).toEqual([task.task_id])
  })

  it('rechecks a coalesced activation when its earlier destination disappears after planning', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'execute' })))
    const task = f.tasks[0]!
    f.activation.bind(f.tasks[1]!.session_id, 'mon_1', [task.task_id])
    const first = { ...f.event(0), observation_id: 'first_owner', notification_recipients: [
      { session_id: task.session_id, monitor_ids: ['mon_0'] }] }
    const second = { ...f.event(1), observation_id: 'second_owner', notification_recipients: [
      { session_id: f.tasks[1]!.session_id, monitor_ids: ['mon_1'] }], observation: { text: 'Actual update', post_time: 101 } }
    f.triage.observe(first); f.triage.observe(second)
    // This creates the whole plan, but the first destination has not accepted
    // its wakeup yet. The second is initially coalesced into that destination.
    expect((await f.triage.decide(second, [task.task_id])).execute).toEqual([])
    f.activation.forget(task.session_id, 'mon_0')
    const restarted = new NotificationTriage(f.path, f.store, f.activation, f.classifyFn)
    expect((await restarted.decide(second, [task.task_id])).execute).toEqual([task.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
  })

  it('accepts explanatory notes consistently while retaining strict task and mode validation', () => {
    expect(() => validateChoices([{ task_id: 'a', mode: 'execute', note: 'Check the current order.' }], ['a'])).not.toThrow()
    expect(() => validateChoices([{ task_id: 'a', mode: 'ignore', note: 'Unrelated sender.' }], ['a'])).not.toThrow()
    for (const choice of [{ task_id: 'a', mode: 'record' }, { task_id: 'a', mode: 'execute', note: '' },
      { task_id: 'foreign', mode: 'execute', note: 'Check.' }, { task_id: 'a', mode: 'complete' },
      { task_id: 'a', mode: 'execute', note: 'x'.repeat(401) }]) {
      expect(() => validateChoices([choice], ['a'])).toThrow('Invalid notification classification')
    }
  })

  it('executes a shared task once when monitors in two Sessions receive the same notification', async () => {
    const f = fixture(async input => input.tasks.map(task => ({ task_id: (task as any).task_id, mode: 'execute' })))
    const task = f.tasks[0]!
    f.activation.bind(f.tasks[1]!.session_id, 'mon_1', [task.task_id])
    const results = await Promise.all([f.triage.decide(f.event(0), [task.task_id]), f.triage.decide(f.event(1), [task.task_id])])
    expect(results[0].execute).toEqual([task.task_id])
    expect(results[1].execute).toEqual([])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
  })

  it('ACKs ignored envelopes durably without loading a Session or preparing its tools; replays need no model', async () => {
    const f = fixture()
    const agentFor = vi.fn(), prepare = vi.fn(), reply = vi.fn(async () => {})
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      config: {}, notificationTriage: f.triage, assistantRouter: { touch: vi.fn() }, agentFor, reply,
      ctx: { osTasks: { store: f.store, activation: f.activation }, osToolDisclosure: { prepare } },
    })
    const accept = Reflect.get(QuerySessionService.prototype, 'acceptEvent')
    const frames = f.tasks.map((_, i) => ({ body: { ...f.event(i), summary: 'Public notification' } }))
    await Promise.all(frames.map(frame => accept.call(service, frame)))
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    expect(agentFor).not.toHaveBeenCalled()
    expect(prepare).not.toHaveBeenCalled()
    expect(reply.mock.calls.every(call => call[2].accepted && call[2].durable)).toBe(true)
    await accept.call(service, frames[0])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    expect(reply).toHaveBeenLastCalledWith('session.event.ack', frames[0], expect.objectContaining({ skipped: 'duplicate_delivery' }))
  })

  it('shares concurrent and restarted deliveries without reading Session histories or task details', async () => {
    const f = fixture(); const read = vi.spyOn(f.store, 'read')
    const results = await Promise.all(f.tasks.map((t, i) => f.triage.decide(f.event(i), [t.task_id])))
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    expect(results.every(result => result.execute.length === 0)).toBe(true)
    expect(JSON.stringify(f.classifyFn.mock.calls[0]![0])).not.toContain('PRIVATE ORIGINAL HISTORY')
    expect(read).toHaveBeenCalledTimes(9) // ledger reads plus local concurrency checks after the decision
    const restarted = new NotificationTriage(f.path, f.store, f.activation, f.classifyFn)
    await restarted.decide(f.event(1), [f.tasks[1]!.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
  })

  it('matches replayed JSON independent of object key order and cancels in-flight decisions on pause', async () => {
    const f = fixture()
    await f.triage.decide(f.event(0), [f.tasks[0]!.task_id])
    const original = f.event(1)
    await f.triage.decide({ ...original, observation: { post_time: 100, text: (original.observation as any).text } }, [f.tasks[1]!.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    const deferred = Promise.withResolvers<EventChoice[]>()
    f.classifyFn.mockImplementation(() => deferred.promise)
    const pending = f.triage.decide({ ...f.event(0), observation_id: 'paused' }, [f.tasks[0]!.task_id])
    f.triage.cancelPending()
    deferred.resolve(f.tasks.map(t => ({ task_id: t.task_id, mode: 'ignore' })))
    await expect(pending).rejects.toThrow('paused')
    expect(readFileSync(f.path, 'utf8')).not.toContain('paused')
  })

  it('records tentative progress once without changing authority/status and retains original evidence across restart', async () => {
    const f = fixture(async input => input.tasks.map((x, i) => ({ task_id: (x as any).task_id,
      mode: (x as any).title === 'Oven' ? 'record' : 'ignore', ...((x as any).title === 'Oven' ? { note: 'Sender has not finally confirmed availability.' } : {}) })))
    const t = f.tasks[2]!
    expect((await f.triage.decide(f.event(2), [t.task_id])).execute).toEqual([])
    const record = f.store.read(t.task_id)
    expect(record).toMatchObject({ status: 'waiting', summary: t.summary, revision: 2 })
    expect(record.markdown).toContain('PRIVATE ORIGINAL HISTORY Oven')
    expect(record.last_observation?.text).toContain('I might return')
    const store = new SessionTaskStore(f.root)
    const restarted = new NotificationTriage(f.path, store, f.activation, f.classifyFn)
    await restarted.decide(f.event(2), [t.task_id])
    expect(store.read(t.task_id).revision).toBe(2)
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
  })

  it('retains cumulative prerequisites across later observations, task rewrites and restart', async () => {
    const f = fixture(); const t = f.tasks[2]!
    for (const [index, note] of ['Safety alert', 'Noah final unavailable', 'Oven offline', 'Maya final unavailable', 'Oven online'].entries()) {
      f.store.recordObservation(t.task_id, index + 1, { id: 'obs_' + index, text: note, note })
    }
    f.store.update(t.session_id, { task_id: t.task_id, expected_revision: 6, markdown: 'Updated task detail' })
    const restarted = new NotificationTriage(f.path, new SessionTaskStore(f.root), f.activation, async input => {
      const oven = input.tasks.find(x => (x as any).task_id === t.task_id) as any
      expect(oven.evidence_ledger.map((x: any) => x.note)).toContain('Noah final unavailable')
      expect(oven.recent_observations.map((x: any) => x.text)).not.toContain('Noah final unavailable')
      return input.tasks.map(x => ({ task_id: (x as any).task_id, mode: (x as any).task_id === t.task_id ? 'execute' : 'ignore' }))
    })
    expect((await restarted.decide(f.event(2), [t.task_id])).execute).toEqual([t.task_id])
    expect(f.store.list().find(x => x.task_id === t.task_id)).not.toHaveProperty('observations')
  })

  it('reads only requested task details and escalates repeated uncertainty without ACKing it as record', async () => {
    const f = fixture(async input => input.tasks.map(x => ({ task_id: (x as any).task_id,
      mode: (x as any).title === 'Oven' ? 'read_task' : 'ignore' })))
    expect((await f.triage.decide(f.event(2), [f.tasks[2]!.task_id])).execute).toEqual([f.tasks[2]!.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(2)
    const details = f.classifyFn.mock.calls[1]![0]
    expect(details.tasks).toHaveLength(1)
    expect(JSON.stringify(details)).toContain('PRIVATE ORIGINAL HISTORY Oven')
    expect(JSON.stringify(details)).not.toContain('PRIVATE ORIGINAL HISTORY Door')
    const replay = await f.triage.decide(f.event(0), [f.tasks[0]!.task_id])
    expect(replay.execute).toEqual([])
    expect(f.classifyFn).toHaveBeenCalledTimes(2)
  })

  it('selects only the task needing execution and preserves its owner', async () => {
    const f = fixture(async input => input.tasks.map(x => ({ task_id: (x as any).task_id, mode: (x as any).title === 'Oven' ? 'execute' : 'ignore' })))
    const out = await Promise.all(f.tasks.map((t, i) => f.triage.decide(f.event(i), [t.task_id])))
    expect(out.map(r => r.execute)).toEqual([[], [], [f.tasks[2]!.task_id]])
    expect(f.store.read(f.tasks[2]!.task_id).session_id).toBe('osa_triage_2')
  })

  it('will not discard changed tasks, active work, closed-task late arrivals, or unseen legacy bindings incorrectly', async () => {
    const f = fixture(); const t = f.tasks[0]!
    await f.triage.decide(f.event(1), [f.tasks[1]!.task_id])
    f.store.update(t.session_id, { task_id: t.task_id, expected_revision: 1, summary: 'User corrected the condition' })
    expect((await f.triage.decide(f.event(0), [t.task_id])).execute).toEqual([t.task_id])
    f.store.update(t.session_id, { task_id: t.task_id, expected_revision: 2, status: 'cancelled' })
    expect((await f.triage.decide(f.event(0), [t.task_id])).execute).toEqual([])
    const active = f.tasks[2]!
    f.store.update(active.session_id, { task_id: active.task_id, expected_revision: 1, status: 'active' })
    expect((await f.triage.decide({ ...f.event(2), observation_id: 'another' }, [active.task_id])).execute).toEqual([active.task_id])
    const { observation_id, ...legacy } = f.event(1)
    expect((await f.triage.decide(legacy, [f.tasks[1]!.task_id])).execute).toEqual([f.tasks[1]!.task_id])
  })

  it('rejects missing/foreign/duplicate choices and a reused notification identity', async () => {
    for (const choices of [[], [{ task_id: 'foreign', mode: 'ignore' }], [{ task_id: 'a', mode: 'complete' }],
      [{ task_id: 'a', mode: 'record', note: '' }], [{ task_id: 'a', mode: 'ignore', execute: true }]]) {
      expect(() => validateChoices(choices, ['a'])).toThrow()
    }
    const f = fixture()
    await f.triage.decide(f.event(0), [f.tasks[0]!.task_id])
    await expect(f.triage.decide({ ...f.event(1), observation: { text: 'Different notification' } }, [f.tasks[1]!.task_id])).rejects.toThrow('identity')
    await expect(f.triage.decide({ ...f.event(0), notification_recipients: [] }, [f.tasks[0]!.task_id])).rejects.toThrow('binding')
  })

  it('hands subscribed tasks to executors when classification fails, without an outbox retry loop', async () => {
    const f = fixture(async () => { throw new Error('Service unavailable') })
    const result = await f.triage.decide(f.event(0), [f.tasks[0]!.task_id])
    expect(result.execute).toEqual([f.tasks[0]!.task_id])
    expect(result.handoff?.fallback).toContain('unavailable')
    expect(result.handoff?.decisions[0]!.note).toContain('classification was unavailable')
    // One retry for a non-timeout failure, then a durable fallback plan that replays need not reclassify.
    expect(f.classifyFn).toHaveBeenCalledTimes(2)
    expect((await f.triage.decide(f.event(1), [f.tasks[1]!.task_id])).execute).toEqual([f.tasks[1]!.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(2)
  })

  it('does not retry a timed-out classification and still does not commit late model output after clear', async () => {
    const f = fixture(async () => { throw Object.assign(new Error('The operation was aborted due to timeout'), { name: 'TimeoutError' }) })
    expect((await f.triage.decide(f.event(0), [f.tasks[0]!.task_id])).execute).toEqual([f.tasks[0]!.task_id])
    expect(f.classifyFn).toHaveBeenCalledTimes(1)
    const deferred = Promise.withResolvers<EventChoice[]>()
    f.classifyFn.mockImplementation(() => deferred.promise)
    const pending = f.triage.decide({ ...f.event(0), observation_id: 'late' }, [f.tasks[0]!.task_id])
    f.triage.clear()
    deferred.resolve(f.tasks.map(t => ({ task_id: t.task_id, mode: 'ignore' })))
    await expect(pending).rejects.toThrow('cleared')
    expect(JSON.parse(readFileSync(f.path, 'utf8'))).not.toHaveProperty('late')
  })

  it('uses one small tool-free request with no Skill, Session, GUI schema or task Markdown', async () => {
    const f = fixture(); const calls: GenerateOptions[] = []
    const ctx = { llm: { async *stream(options: GenerateOptions): AsyncIterable<StreamChunk> {
      calls.push(options)
      const text = JSON.stringify({ choices: [{ task_id: f.tasks[0]!.task_id, mode: 'ignore' }] })
      yield { type: 'block-start', index: 0, blockType: 'text' }
      yield { type: 'text-delta', index: 0, text }
      yield { type: 'block-end', index: 0, block: { type: 'text', text } }
      yield { type: 'usage', usage: { inputTokens: 100, outputTokens: 10 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    } } } as unknown as Context
    const backend = dshNotificationClassifier(ctx, { trajectoryRoot: f.root })
    await backend({ notification: { text: 'Unrelated' }, tasks: [{ task_id: f.tasks[0]!.task_id, title: 'Thermostat', summary: 'Wait for technician' }] }, new AbortController().signal)
    expect(calls).toHaveLength(1)
    expect(calls[0]!.tools).toBeUndefined()
    expect(calls[0]!.sessionId).toBeUndefined()
    expect(JSON.stringify(calls)).not.toContain('PRIVATE ORIGINAL HISTORY')
    expect(JSON.stringify(calls[0]).length).toBeLessThan(8800)
    expect(readFileSync(join(f.root, '_notification_triage', 'decisions.jsonl'), 'utf8')).toContain('inputTokens')
  })
})
