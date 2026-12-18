import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import { CallId, type GenerateOptions, type StreamChunk } from '@deepseek-ai/dsh-llm'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { DshSessionRoutingBackend } from './session-router.js'
import { AssistantSessionRouter, ClientSessionEventFeed, ClientUserAnswerFeed, QuerySessionService } from './sessions.js'
import { SessionTaskStore } from './tasks.js'
import type { WireFrame } from './wire.js'

const owner = 'osa_persistent-owner-01'
const recent = 'osa_recent-owner-0002'
const roots: string[] = []
const directory = () => {
  const root = mkdtempSync(join(tmpdir(), 'osnative-task-routing-'))
  roots.push(root)
  return root
}
afterEach(() => {
  vi.restoreAllMocks()
  for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true })
})

type Response = string | { name: string; args: Record<string, unknown> }
function setup(responses: Response[]) {
  const store = new SessionTaskStore(directory())
  const calls: GenerateOptions[] = []
  const skill = readFileSync(new URL('../skills/task-management/SKILL.md', import.meta.url), 'utf8')
  const readSession = vi.fn(async () => ({
    session: { createdAt: 1 }, events: [{ type: 'user/message', time: 1, data: {
      source: { kind: 'android_query' }, content: [{ type: 'text', text: 'A recent independent request' }],
    } }],
  }))
  const getSkill = vi.fn(async () => ({ name: 'task-management', content: skill }))
  const ctx = {
    osTasks: { store }, sessionQuery: { readSession }, skills: { get: getSkill },
    llm: { async *stream(options: GenerateOptions): AsyncIterable<StreamChunk> {
      calls.push(options)
      const response = responses[calls.length - 1]
      if (response === undefined) throw new Error('Unexpected model call')
      if (typeof response === 'string') {
        yield { type: 'block-start', index: 0, blockType: 'text' }
        yield { type: 'text-delta', index: 0, text: response }
        yield { type: 'block-end', index: 0, block: { type: 'text', text: response } }
      } else {
        const id = CallId('read-' + calls.length)
        const args = JSON.stringify(response.args)
        yield { type: 'block-start', index: 0, blockType: 'tool-call' }
        yield { type: 'tool-call-delta', index: 0, id, name: response.name, argumentsDelta: args }
        yield { type: 'block-end', index: 0, block: { type: 'tool-call', id, name: response.name, arguments: args } }
      }
      yield { type: 'usage', usage: { inputTokens: 10, outputTokens: 3 } }
      yield { type: 'finish', reason: { kind: typeof response === 'string' ? 'stop' : 'tool-calls' } }
    } },
  } as unknown as Context
  const root = directory()
  const backend = new DshSessionRoutingBackend(ctx, { routeMaxCandidates: 1, trajectoryRoot: root })
  return { ctx, store, backend, calls, getSkill, readSession, root }
}

describe('task-guided Session selection', () => {
  it('cannot turn an expired detail-read deadline into an accepted new-Session decision', async () => {
    const { store, backend, getSkill, calls } = setup([{ name: 'skill', args: { name: 'task-management' } }])
    store.create(owner, 'deadline-task', { title: 'Meeting', summary: 'Pending', markdown: 'Work remains' })
    const controller = new AbortController()
    vi.spyOn(AbortSignal, 'timeout').mockReturnValue(controller.signal)
    getSkill.mockImplementation(async () => {
      controller.abort(new Error('Task read timed out'))
      return { name: 'task-management', content: 'Instructions arrived too late.' }
    })
    const result = await backend.decide({ queryId: 'q-expired', text: 'Stop that work.',
      candidates: await backend.loadCandidates([owner]) })
    expect(result.validationError).toBe('ROUTER_TIMEOUT')
    expect(calls).toHaveLength(1)
    // The completed model response still has known usage even if a local read expires.
    expect(result.usage).toEqual({ inputTokens: 10, outputTokens: 3 })
  })

  it('does not repopulate old routes when a model response arrives after run clear', async () => {
    let finish!: (value: { decision: { decision: 'resume'; sessionId: string }; provider: string; model: string; rawOutput: string }) => void
    const pending = new Promise<Parameters<typeof finish>[0]>(resolve => { finish = resolve })
    const entered = Promise.withResolvers<void>()
    const audit = vi.fn()
    const router = new AssistantSessionRouter({
      loadCandidates: async () => [{ sessionId: owner, title: 'Previous responsibility', mostRecent: true, lastActivityAt: 1 }],
      decide: async () => { entered.resolve(); return await pending }, audit,
    })
    router.restore(owner)
    const route = router.resolve(undefined, 'q-old-run', 'Continue earlier work.')
    await entered.promise
    router.clear()
    finish({ decision: { decision: 'resume', sessionId: owner }, provider: 'test', model: 'test', rawOutput: '{}' })
    await expect(route).rejects.toMatchObject({ reason: 'RUNTIME_CLEARED' })
    expect(router.sessionIds()).toEqual([])
    expect(audit).toHaveBeenCalledWith(expect.objectContaining({
      selectedSessionId: null, routeKind: 'not_delivered', fallbackReason: 'RUNTIME_CLEARED',
      modelAttempted: true, modelResult: expect.objectContaining({ model: 'test' }),
    }))
  })

  it('exposes all open tasks without reading their histories or applying the recent-Session cap', async () => {
    const { store, backend, readSession } = setup([])
    for (let i = 0; i < 30; i++) store.create(owner + '-' + i, 'create', {
      title: 'Responsibility ' + i, summary: 'Pending condition ' + i, markdown: 'Full details not in the directory.',
    })
    const candidates = await backend.loadCandidates([recent])
    expect(candidates.flatMap(candidate => candidate.tasks ?? [])).toHaveLength(30)
    expect(candidates.flatMap(candidate => candidate.tasks ?? []).every(task => task.timestamps_clock === 'host_runtime')).toBe(true)
    expect(candidates).toHaveLength(31)
    expect(readSession).toHaveBeenCalledExactlyOnceWith(recent)
    expect(JSON.stringify(candidates)).not.toContain('Full details')
  })

  it('lets the model load the real Skill, inspect a task, select its owner, and accounts for every call', async () => {
    const responses: Response[] = [{ name: 'skill', args: { name: 'task-management' } }]
    const { store, backend, calls, getSkill, root } = setup(responses)
    const task = store.create(owner, 'create', { title: 'Meeting', summary: 'Waiting for the organizer.',
      markdown: 'Private execution detail: the existing calendar object is cal-82.' })
    responses.push({ name: 'os_task_read', args: { task_id: task.task_id } },
      JSON.stringify({ decision: 'resume', session_id: owner }))
    const router = new AssistantSessionRouter(backend)
    router.restore(owner)
    const result = await router.resolve(undefined, 'query-revision', 'Move that meeting to tomorrow.')
    expect(result.sessionId).toBe(owner)
    expect(result.kind).toBe('session_resumed')
    expect(calls).toHaveLength(3)
    expect(getSkill).toHaveBeenCalledOnce()
    expect(JSON.stringify(calls[0]!.messages)).not.toContain('cal-82')
    expect(JSON.stringify(calls[0]!.messages)).toContain('timestamps_clock')
    expect(calls[0]!.system).toContain('created_at and updated_at as runtime record times')
    expect(calls[0]!.tools?.find(tool => tool.name === 'os_task_read')?.description)
      .toContain('Android device context or system time')
    expect(JSON.stringify(calls[2]!.messages)).toContain('cal-82')
    expect(JSON.stringify(calls[1]!.messages)).toContain('# Task management')
    expect(new Set(calls.map(call => call.signal)).size).toBe(1)
    expect(calls.every(call => call.maxTokens === undefined)).toBe(true)
    expect(calls.every(call => call.tools?.every(tool => ['skill', 'os_task_read'].includes(tool.name)))).toBe(true)
    expect(result.routing.token_usage).toMatchObject({ input_tokens: 30, output_tokens: 9 })
    const audit = JSON.parse(readFileSync(join(root, '_routing', 'router.jsonl'), 'utf8').trim())
    expect(audit.model_input.open_tasks).toHaveLength(1)
    expect(audit.model_input.open_tasks[0]).toMatchObject({ timestamps_clock: 'host_runtime',
      created_at: task.created_at, updated_at: task.updated_at })
    expect(audit.model_attempts[0].reads[0].name).toBe('skill')
    expect(JSON.parse(audit.model_attempts[1].reads[0].result)).toMatchObject({
      status: 'success', backend: 'OSNATIVE_TASK_STORE', data: { task_id: task.task_id, markdown: task.markdown,
        timestamps_clock: 'host_runtime' },
    })
  })

  it('does not require a read for an obvious decision and never executes a routing mutation', async () => {
    const { store, backend, calls } = setup([
      { name: 'os_task_update', args: { task_id: 'invented', status: 'cancelled' } },
      JSON.stringify({ decision: 'resume', session_id: owner }),
    ])
    const task = store.create(owner, 'create', { title: 'Meeting', summary: 'Waiting', markdown: 'Still active' })
    const result = await backend.decide({ queryId: 'q', text: 'Cancel that meeting.',
      candidates: await backend.loadCandidates([owner]) })
    expect(result.decision).toEqual({ decision: 'resume', sessionId: owner })
    expect(store.read(task.task_id).status).toBe('active')
    expect(calls).toHaveLength(2)
    expect(result.attempts?.[0]?.validationError).toBe('ROUTER_INVALID_RESPONSE')
  })

  it('does not read tasks outside the supplied directory, including archived task ids', async () => {
    const responses: Response[] = []
    const { store, backend, calls } = setup(responses)
    const old = store.create(owner, 'old', { title: 'Old task', summary: 'Old', markdown: 'Old run secret' })
    store.clear()
    store.create(owner, 'new', { title: 'New task', summary: 'New', markdown: 'New run details' })
    responses.push({ name: 'os_task_read', args: { task_id: old.task_id } },
      JSON.stringify({ decision: 'new' }))
    const result = await backend.decide({ queryId: 'q', text: 'Independent work.',
      candidates: await backend.loadCandidates([owner]) })
    expect(result.attempts?.[0]?.validationError).toBe('ROUTER_INVALID_RESPONSE')
    expect(JSON.stringify(calls)).not.toContain('Old run secret')
  })
})

describe('lazy Session and deterministic OS event recovery', () => {
  function coldObservation() {
    const { backend } = setup([])
    const router = new AssistantSessionRouter(backend)
    router.restore(owner)
    const events = [
      { type: 'user/message', seq: 1, time: 1, data: { content: [{ type: 'text', text: 'Private delegation details' }] } },
      { type: 'turn/start', seq: 2, time: 2, data: { turn: 1 } },
      { type: 'assistant/message', seq: 3, time: 3, data: { turn: 1, step: 1,
        message: { content: [{ type: 'text', text: 'Private response details' }] } } },
      { type: 'turn/end', seq: 4, time: 4, data: { turn: 1, reason: { kind: 'completed' } } },
    ] as SessionEvent[]
    const readSession = vi.fn(async () => ({ events }))
    const resume = vi.fn()
    const prepare = vi.fn()
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      assistantRouter: router, routingGeneration: 0, clientEvents: new ClientSessionEventFeed(),
      clientAnswers: new ClientUserAnswerFeed(), harness: { resume }, ownedSessions: new Set(),
      ctx: { sessionQuery: { readSession }, osToolDisclosure: { prepare } },
    }) as QuerySessionService
    return { service, router, readSession, resume, prepare, events }
  }

  it('lets clients observe a known cold Session without resuming it or disclosing its contents', async () => {
    const { service, readSession, resume, prepare } = coldObservation()
    const result = await service.readClientEvents(owner, 0)
    expect(result).toMatchObject({ state: 'idle', terminal: true, event_seq: 4 })
    expect(result?.events.map(row => row.type)).toEqual(['turn/start', 'assistant/message', 'turn/end', 'idle'])
    expect(JSON.stringify(result)).not.toContain('Private')
    expect((await service.readClientEvents(owner, 4))?.events).toEqual([])
    expect(await service.readClientAnswers(owner, 0)).toMatchObject({ answers: [] })
    expect(readSession).toHaveBeenCalledExactlyOnceWith(owner)
    expect(resume).not.toHaveBeenCalled()
    expect(prepare).not.toHaveBeenCalled()
    expect(service.owns({ id: owner } as never)).toBe(false)
  })

  it('does not read unknown or cleared Session history through the observation API', async () => {
    const { service, router, readSession } = coldObservation()
    expect(await service.readClientEvents(recent, 0)).toBeUndefined()
    router.clear()
    expect(await service.readClientEvents(owner, 0)).toBeUndefined()
    expect(readSession).not.toHaveBeenCalled()
  })

  it('does not report old replayed turn endings as completion of a cold Session wake-up', async () => {
    const { service, events } = coldObservation()
    const before = await service.readClientEvents(owner, 0)
    const feed = Reflect.get(service, 'clientEvents') as ClientSessionEventFeed
    const project = Reflect.get(QuerySessionService.prototype, 'projectEvent')
    Reflect.get(service, 'ownedSessions').add(owner)
    // Android acknowledged the earlier answer but not its trailing turn/end.
    // Resuming this Session replays that ending after the Client took a cursor.
    project.call(service, { id: owner }, events.at(-1))
    expect(await service.readClientEvents(owner, before!.event_seq)).toMatchObject({
      event_seq: before!.event_seq, events: [],
    })
    project.call(service, { id: owner }, {
      type: 'turn/start', seq: 5, time: 5, data: { turn: 2 },
    })
    expect(await service.readClientEvents(owner, before!.event_seq)).toMatchObject({
      state: 'active', terminal: false, events: [{ type: 'turn/start', turn: 2 }],
    })
    project.call(service, { id: owner }, {
      type: 'turn/end', seq: 6, time: 6, data: { turn: 2, reason: { kind: 'completed' } },
    })
    feed.markIdle(owner)
    const after = await service.readClientEvents(owner, before!.event_seq)
    expect(after).toMatchObject({ state: 'idle', terminal: true })
    expect(after?.events.map(row => row.type)).toEqual(['turn/start', 'turn/end', 'idle'])
  })

  it('does not repopulate the Client feed when a cold history read finishes after clear', async () => {
    const { service, readSession, events } = coldObservation()
    const pending = Promise.withResolvers<{ events: SessionEvent[] }>()
    readSession.mockReturnValue(pending.promise)
    const read = service.readClientEvents(owner, 0)
    Reflect.set(service, 'routingGeneration', 1)
    pending.resolve({ events })
    expect(await read).toBeUndefined()
  })

  it('keeps other histories cold at reconnect, then restores the event owner and its Skill view', async () => {
    const { backend, store } = setup([])
    store.create(owner, 'create', { title: 'Old responsibility', summary: 'Still waiting', markdown: 'Outstanding work' })
    const prepare = vi.fn(async () => undefined)
    const agentFor = vi.fn(async () => ({ agent: { session: { events: [] } }, resumed: true }))
    const deliver = vi.fn(async () => undefined)
    const reply = vi.fn(async () => undefined)
    const router = new AssistantSessionRouter(backend)
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      config: { lazySessionReload: true }, assistantRouter: router, replayAfter: new Map(), reloadTail: Promise.resolve(),
      harness: { roots: () => [] }, agentFor, deliver, reply,
      ctx: { osTasks: { store }, osToolDisclosure: { prepare }, logger: { info: vi.fn(), warn: vi.fn() } },
    })
    const reload = Reflect.get(QuerySessionService.prototype, 'beginSessionReload')
    reload.call(service, { body: { active_session_id: recent, session_refs: [
      { session_id: recent, last_event_seq: 0 }, { session_id: owner, last_event_seq: 0 },
    ] } } as WireFrame)
    await service.reloadTail
    expect(agentFor).toHaveBeenCalledExactlyOnceWith(recent, false)
    expect(router.sessionIds()).toContain(owner)
    const event = Reflect.get(QuerySessionService.prototype, 'acceptEvent')
    await event.call(service, { body: { event_id: 'evt-test', session_id: owner,
      monitor_id: 'monitor-test', event_type: 'changed', summary: 'A relevant notification changed.' } } as WireFrame)
    expect(agentFor).toHaveBeenLastCalledWith(owner, false)
    expect(prepare).toHaveBeenCalledOnce()
    expect(deliver).toHaveBeenCalledOnce()
    expect(reply).toHaveBeenLastCalledWith('session.event.ack', expect.anything(),
      expect.objectContaining({ session_id: owner, accepted: true, durable: true }))
  })

  it('does not replace a missing selected history with a new empty Session', async () => {
    const reply = vi.fn(async () => undefined)
    const agentFor = vi.fn(async () => { throw new Error('Session does not exist') })
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      config: {}, preparedClientRoutes: new Map(), agentFor, reply,
      routeClientQuery: vi.fn(async () => ({ sessionId: owner, kind: 'session_resumed', routing: {} })),
      clientEvents: { markError: vi.fn() },
    })
    const accept = Reflect.get(QuerySessionService.prototype, 'acceptQuery')
    await accept.call(service, { body: { query_id: 'q-missing', text: 'Stop earlier work.' } } as WireFrame)
    expect(agentFor).toHaveBeenCalledExactlyOnceWith(owner, false)
    expect(reply).toHaveBeenCalledWith('query.rejected', expect.anything(), expect.anything())
  })
})
