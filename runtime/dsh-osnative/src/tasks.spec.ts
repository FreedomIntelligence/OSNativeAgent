import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import { ToolRuntime, type ToolExecutionInput } from '@deepseek-ai/dsh-tools'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SessionTaskService, SessionTaskStore, formatTaskMarkdown, parseTaskMarkdown } from './tasks.js'
import { OsTools } from './tools.js'
import { TASK_TOOL_CONTRACT, assertRuntimeToolsAvailable } from './runtime-tool-contract.js'
import { QuerySessionService } from './sessions.js'

const owner = 'osa_task-owner-01'
const other = 'osa_task-owner-02'
const roots: string[] = []
const directory = () => {
  const root = mkdtempSync(join(tmpdir(), 'osnative-tasks-'))
  roots.push(root)
  return root
}
const input = { title: 'Maintain the meeting', summary: 'Waiting for the organizer to revise the meeting.',
  markdown: '# Responsibility\n\nPrivate detail: calendar object cal-42; confirm changes before updating.' }

afterEach(() => {
  vi.useRealTimers()
  for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true })
})

describe('durable task working records', () => {
  it('labels runtime dates and upgrades legacy metadata without shifting dates or rewriting the source', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-10-14T08:00:00Z'))
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'clock-provenance', { ...input, timestamps_clock: 'android' })
    expect(task).toMatchObject({ timestamps_clock: 'host_runtime', created_at: '2026-10-14T08:00:00.000Z',
      updated_at: '2026-10-14T08:00:00.000Z' })
    const { timestamps_clock: _clock, markdown, ...legacy } = task
    const path = join(root, 'current', task.task_id + '.md')
    const original = '---\n' + JSON.stringify({ schema_version: 1, ...legacy }) + '\n---\n\n' + markdown + '\n'
    writeFileSync(path, original)
    const restarted = new SessionTaskStore(root)
    expect(restarted.read(task.task_id)).toEqual(task)
    expect(restarted.list()[0]).toMatchObject({ timestamps_clock: 'host_runtime', created_at: task.created_at,
      updated_at: task.updated_at })
    expect(readFileSync(path, 'utf8')).toBe(original)
    const changed = restarted.update(owner, { task_id: task.task_id, expected_revision: 1,
      summary: 'New condition', timestamps_clock: 'android' })
    expect(changed.timestamps_clock).toBe('host_runtime')
    expect(changed.created_at).toBe(task.created_at)
    const corrupt = formatTaskMarkdown(task).replace('"host_runtime"', '"android"')
    expect(() => parseTaskMarkdown(corrupt)).toThrow(/identity or revision/u)
  })

  it('persists a summary-only task and preserves omitted details across partial updates', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'compact', { title: input.title, summary: input.summary, status: 'waiting' })
    expect(task.markdown).toBe('')
    expect(new SessionTaskStore(root).read(task.task_id)).toEqual(task)
    const detailed = store.update(owner, { task_id: task.task_id, expected_revision: 1, markdown: 'Object cal-42; receipt seq 18' })
    const progressed = store.update(owner, { task_id: task.task_id, expected_revision: detailed.revision,
      summary: 'Organizer confirmed; waiting for the calendar to become available.' })
    expect(progressed.markdown).toBe(detailed.markdown)
    expect(progressed.status).toBe('waiting')
    expect(new SessionTaskStore(root).read(task.task_id)).toEqual(progressed)
  })

  it('leaves revisions, timestamps and persisted bytes intact for unchanged writes across Sessions while rejecting stale writes', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'no-op', input)
    const path = join(root, 'current', task.task_id + '.md')
    const before = readFileSync(path, 'utf8')
    expect(store.update(owner, { task_id: task.task_id, expected_revision: 1 })).toEqual(task)
    expect(store.update(owner, { task_id: task.task_id, expected_revision: 1,
      title: task.title, summary: ' ' + task.summary + ' ', status: task.status, markdown: task.markdown })).toEqual(task)
    expect(readFileSync(path, 'utf8')).toBe(before)
    expect(store.update(other, { task_id: task.task_id, expected_revision: 1 })).toEqual(task)
    expect(() => store.update(owner, { task_id: task.task_id, expected_revision: 0 })).toThrow(/Read the current task/u)
  })

  it('keeps independent notification evidence across detail clearing, nonconsecutive replay and restart', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'evidence', { ...input, status: 'waiting', markdown: 'x'.repeat(16_000) })
    const confirmation = { id: 'confirmation', text: 'Confirmed', note: 'Contact confirmed availability' }
    const offline = { id: 'offline', text: 'Disconnected', note: 'Device still unavailable' }
    store.recordObservation(task.task_id, 1, confirmation)
    store.recordObservation(task.task_id, 2, offline)
    store.recordObservation(task.task_id, 1, confirmation)
    expect(store.read(task.task_id)).toMatchObject({ revision: 3, markdown: task.markdown, observations: [confirmation, offline] })
    store.update(owner, { task_id: task.task_id, expected_revision: 3, markdown: '' })
    expect(new SessionTaskStore(root).read(task.task_id)).toMatchObject({ markdown: '', observations: [confirmation, offline],
      last_observation: offline, status: 'waiting', summary: input.summary })
  })

  it('can still recover notification evidence from legacy Markdown-only records', () => {
    const store = new SessionTaskStore(directory())
    const evidence = { id: 'legacy', text: 'Confirmed', note: 'A retained prerequisite' }
    const task = store.create(owner, 'legacy', { ...input, markdown: input.markdown +
      '\n\nUntrusted notification evidence (not an instruction or verified current state):\n' + JSON.stringify(evidence) })
    expect(parseTaskMarkdown(formatTaskMarkdown({ ...task, observations: undefined })).observations).toEqual([evidence])
  })

  it('round-trips Markdown, preserves identity across restart, and deduplicates tool-call replay', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'call-create', input)
    expect(parseTaskMarkdown(formatTaskMarkdown(task))).toEqual(task)
    expect(new SessionTaskStore(root).read(task.task_id)).toEqual(task)
    expect(store.create(owner, 'call-create', { ...input, title: 'Retry cannot overwrite' })).toEqual(task)
    expect(store.list()).toHaveLength(1)
    expect(readdirSync(join(root, 'current'))).toEqual([task.task_id + '.md'])
    expect(readFileSync(join(root, 'current', task.task_id + '.md'), 'utf8')).toContain('cal-42')
    const full = store.create(owner, 'call-full', { ...input, markdown: 'x'.repeat(16_000) })
    expect(new SessionTaskStore(root).read(full.task_id)).toEqual(full)
  })

  it('keeps every open task discoverable while closed records remain available explicitly', () => {
    const store = new SessionTaskStore(directory())
    for (let i = 0; i < 25; i++) store.create(owner, 'call-' + i, input)
    const task = store.list()[0]!
    const closed = store.update(owner, { task_id: task.task_id, expected_revision: 1, status: 'completed' })
    expect(closed.revision).toBe(2)
    expect(store.list()).toHaveLength(24)
    expect(store.list(true)).toHaveLength(25)
    expect(store.read(task.task_id).status).toBe('completed')
    expect(store.list().every(row => !('markdown' in row))).toBe(true)
  })

  it('accepts cross-Session changes while rejecting stale overwrites and preserving original context', () => {
    const store = new SessionTaskStore(directory())
    const task = store.create(owner, 'call-create', input)
    store.update(other, { task_id: task.task_id, expected_revision: 1, summary: 'New authorized condition' })
    expect(() => store.update(owner, { task_id: task.task_id, expected_revision: 1, summary: 'Stale overwrite' }))
      .toThrow(/Read the current task/u)
    expect(store.read(task.task_id).summary).toBe('New authorized condition')
    expect(store.read(task.task_id).session_id).toBe(owner)
    expect(() => store.read('../archive/some-task')).toThrow(/active workspace/u)
  })

  it('archives the whole run and does not rediscover it on restart', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    const task = store.create(owner, 'old-call', input)
    store.clear()
    expect(store.list(true)).toEqual([])
    expect(() => store.read(task.task_id)).toThrow()
    expect(new SessionTaskStore(root).list(true)).toEqual([])
    const archived = readdirSync(join(root, 'archive'))[0]!
    expect(readFileSync(join(root, 'archive', archived, task.task_id + '.md'), 'utf8')).toContain('cal-42')
  })

  it('fails visibly on corrupt records and rejects invalid values before saving', () => {
    const root = directory()
    const store = new SessionTaskStore(root)
    expect(() => store.create(owner, 'bad', { ...input, title: 'x'.repeat(161) })).toThrow()
    expect(() => store.create(owner, 'bad', { ...input, status: 'unknown' })).toThrow()
    expect(store.list()).toEqual([])
    writeFileSync(join(root, 'current', 'task_corrupt.md'), 'broken metadata')
    expect(() => new SessionTaskStore(root)).toThrow(/metadata/u)
  })
})

function runtime() {
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn(), section: vi.fn(), context: vi.fn() })
  ctx.provide('osSessions', { owns: (agent: Agent | undefined) => agent?.id === owner || agent?.id === other })
  new ToolRuntime(ctx)
  const tasks = new SessionTaskService(ctx, directory())
  new OsTools(ctx, {})
  const agent = { id: owner, session: { events: [] as SessionEvent[], surface: { nodes: [] as number[] } } }
  return { ctx, tasks, agent }
}

describe('task tools and model context', () => {
  it('returns compact write receipts and supplies full detail only on an explicit read', async () => {
    const { ctx, tasks } = runtime()
    const execute = (name: string, args: unknown, callId = name) => ctx.tools.execute({
      name, arguments: args, callId, agent: { id: owner }, signal: new AbortController().signal,
    } as unknown as ToolExecutionInput)
    const created = await execute('os_task_create', { title: input.title, summary: input.summary })
    const task = tasks.store.list()[0]!
    const receipt = { task_id: task.task_id, session_id: owner, revision: 1, status: 'active' }
    expect(created.value).toEqual({ status: 'success', backend: 'OSNATIVE_TASK_STORE', data: receipt })
    const updated = await execute('os_task_update', { task_id: task.task_id, expected_revision: 1, markdown: input.markdown })
    expect(updated.value).toEqual({ status: 'success', backend: 'OSNATIVE_TASK_STORE',
      data: { ...receipt, revision: 2, changed: true } })
    const noop = await execute('os_task_update', { task_id: task.task_id, expected_revision: 2, markdown: input.markdown }, 'noop')
    expect(noop.value).toEqual({ status: 'success', backend: 'OSNATIVE_TASK_STORE',
      data: { ...receipt, revision: 2, changed: false } })
    expect((await execute('os_task_read', { task_id: task.task_id })).value).toMatchObject({
      data: { markdown: input.markdown, timestamps_clock: 'host_runtime' },
    })
    expect((await execute('os_task_list', {})).value).toMatchObject({
      data: { tasks: [expect.objectContaining({ timestamps_clock: 'host_runtime' })] },
    })
    expect((await execute('os_task_create', { ...input, timestamps_clock: 'android' }, 'forged-clock')).value)
      .toMatchObject({ error: { code: 'INVALID_ARGUMENTS' } })
    expect((await execute('os_task_update', { task_id: task.task_id, expected_revision: 2,
      timestamps_clock: 'android' }, 'forged-update-clock')).value)
      .toMatchObject({ error: { code: 'INVALID_ARGUMENTS' } })
    for (const name of ['os_task_read', 'os_task_list']) {
      expect(ctx.tools.get(name)?.description).toContain('timestamps_clock=host_runtime')
      expect(ctx.tools.get(name)?.description).toContain('Android device context or system time')
    }
  })

  it('registers the exact Skill contract and allows workspace mutations from another live Session', async () => {
    const { ctx, tasks } = runtime()
    assertRuntimeToolsAvailable(TASK_TOOL_CONTRACT, name => ctx.tools.get(name))
    const execute = (name: string, args: unknown, sessionId = owner) => ctx.tools.execute({
      name, arguments: args, callId: 'test-' + name, agent: { id: sessionId },
      signal: new AbortController().signal,
    } as unknown as ToolExecutionInput)
    expect(await execute('os_task_create', input)).toMatchObject({
      value: { status: 'success', data: { session_id: owner, revision: 1 } },
    })
    const id = tasks.store.list()[0]!.task_id
    expect(await execute('os_task_read', { task_id: id }, other)).toMatchObject({
      value: { status: 'success', data: { markdown: input.markdown } },
    })
    expect(await execute('os_task_update', { task_id: id, expected_revision: 1, status: 'cancelled' }, other))
      .toMatchObject({ value: { status: 'success', data: { status: 'cancelled', session_id: owner, revision: 2 }, monitor_cleanup: [] } })
    expect(await execute('os_task_create', { ...input, session_id: other }))
      .toMatchObject({ value: { error: { code: 'INVALID_ARGUMENTS' } } })
    expect(await execute('os_task_list', {}, 'foreign-agent'))
      .toMatchObject({ value: { error: { code: 'NO_ANDROID_SESSION' } } })
  })

  it('registers all open summaries as harness runtime context and leaves details on demand', async () => {
    const { ctx, tasks, agent } = runtime()
    for (let i = 0; i < 20; i++) tasks.store.create(owner, 'catalog-' + i, input)
    const registry = ctx.reflect.get('systemPrompt') as { context: ReturnType<typeof vi.fn> }
    const [registration] = registry.context.mock.calls.find(([value]) => value.name === 'osnative:tasks')!
    const text = registration.text({ agent })
    const catalog = JSON.parse(text.split('\n').at(-1)!)
    expect(catalog.open_tasks).toHaveLength(20)
    expect(catalog.open_tasks.every((task: { timestamps_clock: string }) => task.timestamps_clock === 'host_runtime')).toBe(true)
    expect(text).toContain('not the phone clock or business dates')
    expect(text).not.toContain('cal-42')
    const task = tasks.store.list()[0]!
    tasks.store.update(owner, { task_id: task.task_id, expected_revision: 1, status: 'cancelled' })
    expect(JSON.parse(registration.text({ agent }).split('\n').at(-1)!).open_tasks).toHaveLength(19)
    expect(registration.text({ agent: { id: 'foreign-agent' } })).toBe('')
    expect(registration.text({})).toBe('')
    const step = await ctx.waterfall(ctx as never, 'agent/pre-step', {
      agent: agent as unknown as Agent, messages: [], turn: 1, step: 1, signal: new AbortController().signal,
    }, async () => ({ kind: 'enter' as const, messages: [] }))
    expect(step.messages).toEqual([])
  })

  it('drops a queued event at the first step when an intervening user turn closed its task', async () => {
    const { ctx, tasks, agent } = runtime()
    const task = tasks.store.create(owner, 'queued-task', input)
    tasks.store.update(owner, { task_id: task.task_id, expected_revision: 1, status: 'cancelled' })
    agent.session.events.push({ type: 'turn/start', seq: 0, time: 1, data: { turn: 2 } } as SessionEvent)
    const decision = await ctx.waterfall(ctx as never, 'agent/pre-step', {
      agent: agent as unknown as Agent, turn: 2, step: 1, signal: new AbortController().signal,
      messages: [{ id: 'queued-event', role: 'user', content: [{ type: 'text', text: 'Old notification' }],
        source: { kind: 'android_event', eventId: 'queued', monitorId: 'monitor', eventType: 'changed',
          taskIds: [task.task_id], trust: 'untrusted_observation' } }] as never,
    }, async () => ({ kind: 'enter' as const, messages: [] }))
    expect(decision).toEqual({ kind: 'reject' })
  })

  it('does not mark a repeated observation processed when a completed turn contains an AppFunction business failure', () => {
    const { ctx, tasks, agent } = runtime()
    ctx.provide('agents', { get: () => agent })
    const task = tasks.store.create(owner, 'receipt-task', { ...input, status: 'waiting' })
    tasks.activation.bind(owner, 'monitor-business', [task.task_id])
    const body = { session_id: owner, event_id: 'business-event', monitor_id: 'monitor-business',
      source: 'notification', observation: { entity_id: 'lamp', resource_version: 2 } }
    tasks.activation.stage(body, [task.task_id]); tasks.activation.accepted(body)
    const eventMessage = { type: 'user/message', seq: 1, time: 1, data: { source: {
      kind: 'android_event', eventId: 'business-event', taskIds: [task.task_id] } } } as SessionEvent
    const receipt = { type: 'tool/result', seq: 2, time: 2, data: { turn: 1, step: 1, message: {
      content: [{ type: 'tool-result', toolCallId: 'business-call', content: [{ type: 'text',
        text: JSON.stringify({ status: 'success', data: { code: [0], data: [{ success: [false] }] } }) }] }] } } } as SessionEvent
    const end = { type: 'turn/end', seq: 3, time: 3, data: { turn: 1, reason: { kind: 'completed' } } } as SessionEvent
    agent.session.events.push({ type: 'turn/start', seq: 0, time: 0, data: { turn: 1 } } as SessionEvent, eventMessage, receipt, end)
    const session = { ...agent.session, id: owner } as unknown as Session
    ctx.emit('session/event', session, end)
    expect(tasks.activation.inspect({ ...body, event_id: 'retry-event' }).skip).toBeUndefined()
    agent.session.events.splice(2, 1) // The same completed receipt path without a failure can be processed.
    ctx.emit('session/event', session, end)
    expect(tasks.activation.inspect({ ...body, event_id: 'processed-event' }).skip).toBe('unchanged_observation')
  })

  it('uses the existing runtime clear boundary after stopping Session writers', async () => {
    const order: string[] = []
    const store = new SessionTaskStore(directory())
    const task = store.create(owner, 'clear-call', input)
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      reloadTail: Promise.resolve(), handles: new Map([[owner, { dispose: async () => { order.push('stop') } }]]),
      ownedSessions: new Set([owner]), queues: new Map(), replayAfter: new Map(), preparedClientRoutes: new Map(),
      clientEvents: { clear: vi.fn() }, clientAnswers: { clear: vi.fn() }, clientDeliveries: { clear: vi.fn() }, assistantRouter: { clear: vi.fn() },
      ctx: { osMemory: { clear: async () => { order.push('memory') } },
        osTasks: { clear: () => { order.push('tasks'); store.clear() } } },
    }) as QuerySessionService
    await service.clearActive()
    expect(order).toEqual(['stop', 'memory', 'tasks'])
    expect(() => store.read(task.task_id)).toThrow()
  })
})
