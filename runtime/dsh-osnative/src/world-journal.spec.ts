import { afterEach, describe, expect, it, vi } from 'vitest'
import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { SessionTaskStore } from './tasks.js'
import { TaskActivationStore } from './task-activation.js'
import { NotificationTriage, unfenced, type EventChoice, type TriageInput } from './event-triage.js'
import { QuerySessionService } from './sessions.js'
import { WorldJournal } from './world-journal.js'
import { AndroidStateContextService, AndroidStateProjection } from './state.js'
import type { JsonObject } from './wire.js'

const roots: string[] = []
afterEach(() => { for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true }); vi.restoreAllMocks() })

const SECRETARY = 'Secretary: the 15:00 board meeting moved to 13:00 today, you must attend in person.'

function journalAt(root: string): WorldJournal {
  return new WorldJournal(join(root, 'current', 'world-journal.jsonl'), join(root, 'current', 'world-journal-cursors.json'))
}

function notification(id: string, pkg: string, text: string, extra: JsonObject = {}): JsonObject {
  return { observation_id: id, source: 'notification', event_type: 'posted', package: pkg,
    occurred_at: '2027-07-10T08:00:00Z', observation: { text, post_time: 100 }, ...extra }
}

/** A flight task watches only the ticket App; a work task watches only WeChat. */
function fixture(choose: (input: TriageInput) => EventChoice[]) {
  const root = mkdtempSync(join(tmpdir(), 'journal-')); roots.push(root)
  const store = new SessionTaskStore(root)
  const flight = store.create('osa_flight_session', 'create', { title: 'Manage HA102 flight', status: 'waiting',
    summary: 'Keep the 14:00 HA102 booking workable; rebook if the user cannot make it.' })
  const work = store.create('osa_work_session0', 'create', { title: 'Collect expense receipts', status: 'waiting',
    summary: 'File receipts the colleague sends on WeChat.' })
  const activation = new TaskActivationStore(join(root, 'current', 'activation.json'), () => store.list(true))
  activation.bind(flight.session_id, 'mon_flight', [flight.task_id])
  activation.bind(work.session_id, 'mon_wechat', [work.task_id])
  const journal = journalAt(root)
  const classify = vi.fn(async (input: TriageInput) => choose(input))
  const triage = new NotificationTriage(join(root, 'current', 'event-triage.json'), store, activation, classify, journal)
  const delivery = (task: typeof flight, monitor: string, body: JsonObject): JsonObject => ({ ...body,
    event_id: 'evt_' + String(body.observation_id), session_id: task.session_id, monitor_id: monitor, matched_monitor_ids: [monitor],
    summary: 'An App posted a notification.', notification_recipients: [{ session_id: task.session_id, monitor_ids: [monitor] }] })
  return { root, store, flight, work, activation, journal, classify, triage, delivery }
}

const byTitle = (input: TriageInput, title: string) => input.tasks.find(task => (task as { title: string }).title === title) as {
  task_id: string; subscribed: boolean; unseen_background_ids: string[] }

describe('world journal', () => {
  it('de-duplicates live, replayed and monitored arrivals and scopes a new task to later observations', () => {
    const root = mkdtempSync(join(tmpdir(), 'journal-')); roots.push(root)
    const store = new SessionTaskStore(root)
    const journal = journalAt(root)
    expect(journal.observe(notification('obs_before', 'com.tencent.mm', 'Old chat'))).toBeDefined()
    const task = store.create('osa_flight_session', 'create', { title: 'Flight', summary: 'Flight', status: 'waiting' })
    journal.observe(notification('obs_after', 'com.tencent.mm', SECRETARY, { monitored: false }))
    expect(journal.observe(notification('obs_after', 'com.tencent.mm', SECRETARY, { monitor_id: 'mon_x' }))).toBeUndefined()
    expect(journal.observe({ ...notification('obs_removed', 'com.tencent.mm', 'x'), event_type: 'removed' })).toBeUndefined()
    expect(journal.observe({ observation_id: 'obs_battery', source: 'battery', event_type: 'low' })).toBeUndefined()
    // Creation timestamps share the host clock with arrivals; equal stamps would be ambiguous.
    const scoped = journal.pendingFor({ ...task, created_at: new Date(Date.now() - 1).toISOString() })
    expect(scoped.map(entry => entry.observation_id)).toContain('obs_after')
    expect(journal.pendingFor({ ...task, created_at: '2999-01-01T00:00:00Z' })).toEqual([])
  })

  it('keeps messages visible behind frequent state deltas and merges the deltas for triage', () => {
    const root = mkdtempSync(join(tmpdir(), 'journal-')); roots.push(root)
    const journal = journalAt(root)
    const task = { task_id: 'task_x', created_at: '2000-01-01T00:00:00Z' }
    journal.observe(notification('obs_msg', 'com.tencent.mm', SECRETARY))
    for (let percent = 80; percent > 55; percent -= 1) {
      journal.observeState('state_' + percent, '2027-07-10T08:00:00Z', 'battery_changed',
        { battery: { percent, charging: false, sampled_at: 'volatile-' + percent } })
    }
    journal.observeState('state_location', '2027-07-10T08:05:00Z', 'location_changed', { location: { latitude: 31.2, longitude: 121.5 } })
    const forExecutor = journal.pendingFor(task)
    expect(forExecutor.map(entry => entry.observation_id)).toEqual(['obs_msg'])
    const forTriage = journal.pendingFor(task, { state: true })
    expect(forTriage).toHaveLength(2)
    expect(forTriage[1]!.reason).toBe('battery_changed, location_changed')
    expect(forTriage[1]!.changed).toEqual({ battery: { percent: 56, charging: false }, location: { latitude: 31.2, longitude: 121.5 } })
  })

  it('journals accepted Android state deltas but not stale or gapped ones', () => {
    const root = mkdtempSync(join(tmpdir(), 'journal-')); roots.push(root)
    const journal = journalAt(root)
    const projection = new AndroidStateProjection()
    const head = { state_instance_id: 'state_a', clock_epoch: 0, observed_at: '2027-07-10T08:00:00Z', device_elapsed_realtime_ms: 1 }
    projection.acceptSnapshot({ ...head, revision: 1, state: { location: { available: false } } })
    const send = vi.fn(async () => {})
    const service = Object.assign(Object.create(AndroidStateContextService.prototype), {
      projection, resyncPending: false, ctx: { osTasks: { journal }, osAndroid: { send } } })
    const accept = (body: JsonObject) => Reflect.get(AndroidStateContextService.prototype, 'acceptDelta').call(service, { body })
    accept({ ...head, revision: 2, reason: 'location_changed', changed: { location: { available: true, latitude: 31.2, longitude: 121.5 } } })
    accept({ ...head, revision: 2, reason: 'location_changed', changed: { location: { available: true, latitude: 0, longitude: 0 } } })
    accept({ ...head, revision: 5, reason: 'battery_changed', changed: { battery: { percent: 10 } } })
    const entries = journal.pendingFor({ task_id: 't', created_at: '2000-01-01T00:00:00Z' }, { state: true })
    expect(entries).toHaveLength(1)
    expect(entries[0]).toMatchObject({ observation_id: 'state_state_a_2', reason: 'location_changed',
      changed: { location: { available: true, latitude: 31.2, longitude: 121.5 } } })
    expect(send).toHaveBeenCalledWith('system.state.resync', { reason: 'revision_gap' })
  })

  it('persists entries and monotonic review cursors across restart and forgets them on clear', () => {
    const root = mkdtempSync(join(tmpdir(), 'journal-')); roots.push(root)
    const journal = journalAt(root)
    const task = { task_id: 'task_x', created_at: '2000-01-01T00:00:00Z' }
    journal.observe(notification('obs_1', 'a', 'one'))
    journal.observe(notification('obs_2', 'a', 'two'))
    journal.advance([task.task_id], 1)
    journal.advance([task.task_id], 0)
    const restarted = journalAt(root)
    expect(restarted.head()).toBe(2)
    expect(restarted.pendingFor(task).map(entry => entry.observation_id)).toEqual(['obs_2'])
    expect(restarted.observe(notification('obs_2', 'a', 'two'))).toBeUndefined()
    restarted.clear()
    expect(restarted.head()).toBe(0)
  })
})

describe('waking tasks from observations outside their own subscriptions', () => {
  it('wakes the flight task in its own Session when the work task\'s WeChat monitor sees the secretary', async () => {
    const f = fixture(input => input.tasks.map(task => ({ task_id: (task as { task_id: string }).task_id,
      mode: (task as { title: string }).title.includes('flight') ? 'execute' as const : 'ignore' as const,
      ...((task as { title: string }).title.includes('flight') ? { note: 'Meeting now conflicts with the 14:00 departure.' } : {}) })))
    const body = f.delivery(f.work, 'mon_wechat', notification('obs_secretary', 'com.tencent.mm', SECRETARY))
    f.journal.observe(body)
    const result = await f.triage.decide(body, [f.work.task_id])
    const input = f.classify.mock.calls[0]![0]
    expect(byTitle(input, 'Collect expense receipts').subscribed).toBe(true)
    expect(byTitle(input, 'Manage HA102 flight').subscribed).toBe(false)
    expect(result.execute).toEqual([])
    expect(result.skipped).toBe('notification_triage')
    expect(result.cross).toEqual([expect.objectContaining({ task_id: f.flight.task_id, session_id: f.flight.session_id })])
    expect(result.cross![0]!.handoff.decisions[0]!.note).toContain('conflicts')
    expect(JSON.stringify(result.cross![0]!.handoff.notifications)).toContain('board meeting')
  })

  it('shows an unmonitored WeChat message to the flight task when a later ticket notification wakes it', async () => {
    const f = fixture(input => input.tasks.map(task => ({ task_id: (task as { task_id: string }).task_id,
      mode: (task as { title: string }).title.includes('flight') ? 'execute' as const : 'ignore' as const })))
    // Nobody subscribed to WeChat: the message is only journaled.
    f.journal.observe(notification('obs_secretary', 'com.tencent.mm', SECRETARY, { monitored: false }))
    const promo = f.delivery(f.flight, 'mon_flight', notification('obs_promo', 'com.dynamicworld.ticketbooking', 'Upgrade to business for $80'))
    f.journal.observe(promo)
    const result = await f.triage.decide(promo, [f.flight.task_id])
    const input = f.classify.mock.calls[0]![0]
    expect(JSON.stringify(input.background_observations)).toContain('board meeting')
    expect(byTitle(input, 'Manage HA102 flight').unseen_background_ids).toEqual(['obs_secretary'])
    expect(result.execute).toEqual([f.flight.task_id])
    expect(JSON.stringify(result.handoff?.background_observations)).toContain('board meeting')
    // Reviewed background is not repeated on the next classification.
    const later = f.delivery(f.flight, 'mon_flight', notification('obs_gate', 'com.dynamicworld.ticketbooking', 'Gate B12'))
    f.journal.observe(later)
    await f.triage.decide(later, [f.flight.task_id])
    expect(byTitle(f.classify.mock.calls[1]![0], 'Manage HA102 flight').unseen_background_ids).toEqual([])
  })

  it('keeps observations pending for an unsubscribed task whose view was recorded rather than reviewed', async () => {
    const f = fixture(input => input.tasks.map(task => ({ task_id: (task as { task_id: string }).task_id,
      mode: (task as { subscribed: boolean }).subscribed ? 'ignore' as const : 'record' as const,
      ...((task as { subscribed: boolean }).subscribed ? {} : { note: 'Might matter later.' }) })))
    f.journal.observe(notification('obs_secretary', 'com.tencent.mm', SECRETARY, { monitored: false }))
    const promo = f.delivery(f.flight, 'mon_flight', notification('obs_promo', 'com.dynamicworld.ticketbooking', 'Promo'))
    f.journal.observe(promo)
    expect((await f.triage.decide(promo, [f.flight.task_id])).cross).toBeUndefined()
    // A record for an unsubscribed task writes no evidence.
    expect(f.store.read(f.work.task_id).revision).toBe(1)
    const next = f.delivery(f.flight, 'mon_flight', notification('obs_promo2', 'com.dynamicworld.ticketbooking', 'Promo 2'))
    f.journal.observe(next)
    await f.triage.decide(next, [f.flight.task_id])
    const input = f.classify.mock.calls[1]![0]
    expect(byTitle(input, 'Collect expense receipts').unseen_background_ids).toEqual(expect.arrayContaining(['obs_secretary', 'obs_promo']))
    expect(byTitle(input, 'Manage HA102 flight').unseen_background_ids).toEqual([])
  })

  it('does not advance review cursors or wake unsubscribed tasks when classification falls back', async () => {
    const f = fixture(() => { throw Object.assign(new Error('timed out'), { name: 'TimeoutError' }) })
    f.journal.observe(notification('obs_secretary', 'com.tencent.mm', SECRETARY, { monitored: false }))
    const promo = f.delivery(f.flight, 'mon_flight', notification('obs_promo', 'com.dynamicworld.ticketbooking', 'Promo'))
    const result = await f.triage.decide(promo, [f.flight.task_id])
    expect(result.execute).toEqual([f.flight.task_id])
    expect(result.cross).toBeUndefined()
    expect(f.journal.pendingFor(f.flight).map(entry => entry.observation_id)).toContain('obs_secretary')
  })

  it('accepts a fenced JSON answer as the same answer', () => {
    expect(JSON.parse(unfenced('```json\n{"choices":[]}\n```'))).toEqual({ choices: [] })
    expect(unfenced('{"choices":[]}')).toBe('{"choices":[]}')
  })
})

describe('executor wake-up context', () => {
  function service(f: ReturnType<typeof fixture>) {
    const sessions = new Map([f.flight.session_id, f.work.session_id].map(id => [id, { id, session: { events: [] as unknown[] } }]))
    const deliver = vi.fn(async (agent: { session: { events: unknown[] } }, message: unknown) => {
      agent.session.events.push({ type: 'user/message', seq: agent.session.events.length, data: message })
    })
    const reply = vi.fn(async () => {})
    const instance = Object.assign(Object.create(QuerySessionService.prototype), {
      config: {}, notificationTriage: f.triage, assistantRouter: { touch: vi.fn() }, reply, deliver,
      agentFor: vi.fn(async (id: string) => ({ agent: sessions.get(id)!, resumed: true })),
      harness: { flush: vi.fn(async () => {}) },
      ctx: { osTasks: { store: f.store, activation: f.activation, journal: f.journal }, osToolDisclosure: { prepare: vi.fn(async () => {}) } },
    })
    const accept = (body: JsonObject) => Reflect.get(QuerySessionService.prototype, 'acceptEvent').call(instance, { body })
    return { deliver, reply, accept }
  }

  it('delivers a cross-task wake-up once with its background, even when the outbox row is replayed', async () => {
    const f = fixture(input => input.tasks.map(task => ({ task_id: (task as { task_id: string }).task_id,
      mode: (task as { subscribed: boolean }).subscribed ? 'ignore' as const : 'execute' as const })))
    const s = service(f)
    f.journal.observe(notification('obs_earlier', 'com.android.mms', 'Bank: card ending 0042 charged $12', { monitored: false }))
    const body = f.delivery(f.work, 'mon_wechat', notification('obs_secretary', 'com.tencent.mm', SECRETARY))
    await s.accept(body)
    expect(s.deliver).toHaveBeenCalledTimes(1)
    const [agent, message] = s.deliver.mock.calls[0]!
    expect(agent.id).toBe(f.flight.session_id)
    const text = JSON.stringify(message)
    expect(text).toContain('Another Session')
    expect(text).toContain('board meeting')
    expect(text).toContain('Bank: card ending 0042')
    expect((message as { source: { eventId: string; taskIds: string[] } }).source).toMatchObject({ taskIds: [f.flight.task_id] })
    expect((message as { source: { eventId: string } }).source.eventId).toMatch(/^xevt_/u)
    expect(s.reply).toHaveBeenLastCalledWith('session.event.ack', { body }, expect.objectContaining({ accepted: true, skipped: 'notification_triage' }))
    await s.accept(body)
    expect(s.deliver).toHaveBeenCalledTimes(1)
  })

  it('gives a deadline wake-up the unmonitored messages and retained evidence it has not reviewed', async () => {
    const f = fixture(() => [])
    const s = service(f)
    f.activation.bind(f.flight.session_id, 'mon_deadline', [f.flight.task_id])
    f.store.recordObservation(f.flight.task_id, 1, { id: 'obs_old', text: 'Airline: schedule may change', note: 'Possible retiming; not confirmed.' })
    f.journal.observe(notification('obs_secretary', 'com.tencent.mm', SECRETARY, { monitored: false }))
    await s.accept({ event_id: 'evt_deadline', session_id: f.flight.session_id, monitor_id: 'mon_deadline',
      matched_monitor_ids: ['mon_deadline'], source: 'time', event_type: 'deadline_reached', package: 'org.osnative.agent',
      occurred_at: '2027-07-10T09:00:00Z', summary: 'A registered deadline was reached.', observation: {} })
    expect(f.classify).not.toHaveBeenCalled()
    const text = JSON.stringify(s.deliver.mock.calls[0]![1])
    expect(text).toContain('Background observations not yet reviewed')
    expect(text).toContain('board meeting')
    expect(text).toContain('Possible retiming')
    expect(f.journal.pendingFor(f.flight)).toEqual([])
  })

  it('carries the current revision and explicitly marks incomplete task notes', async () => {
    const f = fixture(() => [])
    const s = service(f)
    f.store.update(f.flight.session_id, { task_id: f.flight.task_id, expected_revision: 1, markdown: 'x'.repeat(4000) })
    f.activation.bind(f.flight.session_id, 'mon_deadline', [f.flight.task_id])
    await s.accept({ event_id: 'evt_notes', session_id: f.flight.session_id, monitor_id: 'mon_deadline',
      matched_monitor_ids: ['mon_deadline'], source: 'time', event_type: 'deadline_reached',
      occurred_at: '2027-07-10T09:00:00Z', summary: 'A registered deadline was reached.', observation: {} })
    const message = s.deliver.mock.calls[0]![1] as { content: { text: string }[] }
    const packet = message.content[0]!.text.split('\n').flatMap(line => {
      try { const value = JSON.parse(line); return Array.isArray(value) ? value : [] } catch { return [] }
    }).find(value => value.task_id === f.flight.task_id && 'notes' in value)
    expect(packet).toMatchObject({ revision: 2, notes_truncated: true, summary: f.flight.summary })
    expect(packet.notes).toHaveLength(3000)
    expect(message.content[0]!.text).not.toContain('os_task_read is not needed for these tasks')
  })
})
