import { appendFileSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Readable } from 'node:stream'
import { once } from 'node:events'
import type { Server } from 'node:http'
import { Context } from '@deepseek-ai/cordis'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AgentClientService, parseDeliveriesRequest, parseSessionAnswersRequest, parseSessionEventsRequest } from './client.js'
import { LongTermMemoryService, MEMORY_ARCHIVE_DIR, MEMORY_FILE, formatRecapEntry } from './memory.js'
import { CLIENT_ANSWERS_PROTOCOL, ClientEventCursorError, ClientUserAnswerFeed, QuerySessionService, SessionRoutingUnavailable } from './sessions.js'
import { SessionTaskService, SessionTaskStore } from './tasks.js'
import { RollingPollStore } from './rolling-poll.js'
import { AndroidOfflineError } from './link.js'
import { ClientDeliveryFeed, CLIENT_DELIVERIES_PROTOCOL, DeliveryCursorAheadError } from './public-deliveries.js'

describe('authenticated model recovery control', () => {
  it.each([true, false])('keeps resume behind local client authentication (%s)', async authorized => {
    const resumeNow = vi.fn(() => 1)
    const android = { request: vi.fn() }
    const respond = vi.fn()
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osModelRecovery: { resumeNow }, osAndroid: android }, authorized: () => authorized, respond,
    })
    const request = Object.assign(Readable.from([Buffer.from(JSON.stringify({ operation: 'resume_model_requests' }))]),
      { method: 'POST', url: '/v1/control' })
    await Reflect.get(AgentClientService.prototype, 'handle').call(client, request, {})
    expect(respond.mock.calls[0]![1]).toBe(authorized ? 200 : 401)
    expect(resumeNow).toHaveBeenCalledTimes(authorized ? 1 : 0)
    expect(android.request).not.toHaveBeenCalled()
  })
})

describe('authenticated local status while Android is offline', () => {
  async function fixture(connected = false) {
    const directory = mkdtempSync(join(tmpdir(), 'osa-client-http-'))
    const tokenPath = join(directory, 'client.token')
    const ctx = new Context()
    ctx.provide('logger', { info: vi.fn() })
    const android = { connected, request: vi.fn(async () => {
      throw new AndroidOfflineError()
    }) }
    const bridgeStatus = vi.fn(async () => ({ enabled: true, serial: 'emulator-fixture',
      transport_ready: true, transport_uid: '2000' }))
    ctx.provide('osAndroid', android)
    ctx.provide('osCapabilities', { status: () => ({ ready: false }) })
    ctx.provide('appfnBridge', { status: bridgeStatus })
    ctx.provide('osMemory', { status: () => ({ enabled: true, entry_count: 0 }) })
    ctx.provide('osTasks', { status: () => ({ task_count: 0 }) })
    ctx.provide('osAuthorization', undefined)
    ctx.provide('osSessions', { clientAnswerStreamId: () => 'http-fixture-stream', clientDeliveryStreamId: () => 'delivery-fixture-stream' })
    const client = new AgentClientService(ctx, { clientPort: 0, clientTokenPath: tokenPath })
    const server = Reflect.get(client, 'server') as Server
    if (!server.listening) await once(server, 'listening')
    const address = server.address() as { port: number }
    const url = `http://127.0.0.1:${address.port}/v1/status`
    const token = readFileSync(tokenPath, 'utf8').trim()
    return { android, bridgeStatus,
      get: (credential = token) => fetch(url, { headers: { Authorization: `Bearer ${credential}` } }),
      close: async () => {
        await new Promise<void>(resolveClose => server.close(() => resolveClose()))
        rmSync(directory, { recursive: true, force: true })
      } }
  }

  it('returns HTTP 200 host diagnostics without calling offline Android control or claiming readiness', async () => {
    const h = await fixture()
    try {
      const response = await h.get()
      expect(response.status).toBe(200)
      expect(await response.json()).toMatchObject({
        android_connected: false, agent_enabled: false, accessibility_connected: false,
        capability_catalog: { ready: false },
        appfunctions_bridge: { enabled: true, serial: 'emulator-fixture', transport_ready: true, transport_uid: '2000' },
        runtime: { user_answer_api: CLIENT_ANSWERS_PROTOCOL, user_answer_stream_id: 'http-fixture-stream' },
        memory: { enabled: true, entry_count: 0 }, tasks: { task_count: 0 },
      })
      expect(h.android.request).not.toHaveBeenCalled()
      expect(h.bridgeStatus).toHaveBeenCalledOnce()
    } finally { await h.close() }
  })

  it('keeps HTTP 401 authentication ahead of every offline status read', async () => {
    const h = await fixture()
    try {
      const response = await h.get('incorrect-fixture-token')
      expect(response.status).toBe(401)
      expect(await response.json()).toEqual({ error: 'UNAUTHORIZED' })
      expect(h.android.request).not.toHaveBeenCalled()
      expect(h.bridgeStatus).not.toHaveBeenCalled()
    } finally { await h.close() }
  })

  it('returns offline diagnostics when the Android link disconnects during its status request', async () => {
    const h = await fixture(true)
    try {
      const response = await h.get()
      expect(response.status).toBe(200)
      expect(await response.json()).toMatchObject({ android_connected: false, agent_enabled: false })
      expect(h.android.request).toHaveBeenCalledOnce()
    } finally { await h.close() }
  })
})

describe('permission management API', () => {
  async function call(authorized: boolean, service: unknown, body: unknown) {
    const respond = vi.fn()
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osAuthorization: service }, authorized: () => authorized, respond,
    })
    await Reflect.get(AgentClientService.prototype, 'handle').call(client,
      Object.assign(Readable.from([Buffer.from(JSON.stringify(body))]),
        { method: 'POST', url: '/v1/authorization' }), {})
    return respond
  }

  it('requires existing client authentication before any grant operation', async () => {
    const manage = vi.fn()
    const respond = await call(false, { manage }, { operation: 'grant' })
    expect(respond).toHaveBeenCalledWith(expect.anything(), 401, { error: 'UNAUTHORIZED' })
    expect(manage).not.toHaveBeenCalled()
  })

  it('does not install or enable permissions through the API when disabled', async () => {
    const respond = await call(true, undefined, { operation: 'grant' })
    expect(respond).toHaveBeenCalledWith(expect.anything(), 409, { error: 'AUTHORIZATION_DISABLED' })
  })

  it('passes an authenticated operation to the enabled service', async () => {
    const manage = vi.fn(() => ({ revoked: true }))
    const body = { operation: 'revoke_session', session_id: 'osa_permissions-1' }
    const respond = await call(true, { manage }, body)
    expect(manage).toHaveBeenCalledWith(body)
    expect(respond).toHaveBeenCalledWith(expect.anything(), 200, { revoked: true })
  })
})

describe('routing failure does not acknowledge or execute a user request', () => {
  it('returns a retryable HTTP error before enqueueing anything on Android', async () => {
    const request = vi.fn(async () => ({ body: { agent_enabled: true } }))
    const submitted = vi.fn()
    const respond = vi.fn()
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osAndroid: { request }, osSessions: {
        prepareClientQueryRoute: vi.fn(async () => { throw new SessionRoutingUnavailable('ROUTER_TIMEOUT') }),
        noteClientQuerySubmitted: submitted,
      } }, authorized: () => true, respond,
    })
    const handle = Reflect.get(AgentClientService.prototype, 'handle') as (
      this: unknown, request: unknown, response: unknown,
    ) => Promise<void>
    await handle.call(client, Object.assign(Readable.from([Buffer.from(JSON.stringify({ text: '停止原任务' }))]),
      { method: 'POST', url: '/v1/query' }), {})
    expect(request).toHaveBeenCalledOnce() // activation check only
    expect(submitted).not.toHaveBeenCalled()
    expect(respond).toHaveBeenCalledWith(expect.anything(), 503, expect.objectContaining({
      accepted: false, retryable: true, error: 'SESSION_ROUTING_UNAVAILABLE',
      delivery_status: 'not_delivered', routing: {},
    }))
  })

  it('keeps an Android Query retryable without creating an empty Agent Session', async () => {
    const reply = vi.fn()
    const agentFor = vi.fn()
    const service = Object.assign(Object.create(QuerySessionService.prototype), {
      config: {}, preparedClientRoutes: new Map(), reply, agentFor,
      routeClientQuery: vi.fn(async () => { throw new SessionRoutingUnavailable('ROUTER_TIMEOUT') }),
    })
    const accept = Reflect.get(QuerySessionService.prototype, 'acceptQuery') as (
      this: unknown, frame: unknown,
    ) => Promise<void>
    const frame = { body: { query_id: 'q_stop', text: '停止原任务' } }
    await accept.call(service, frame)
    expect(agentFor).not.toHaveBeenCalled()
    expect(reply).toHaveBeenCalledWith('query.rejected', frame, expect.objectContaining({
      query_id: 'q_stop', retryable: true, code: 'SESSION_ROUTING_UNAVAILABLE',
    }))
  })
})

describe('Agent Client session events request', () => {
  it('parses one valid cursor request and bounded long poll', () => {
    expect(parseSessionEventsRequest(new URL(
      'http://127.0.0.1/v1/sessions/osa_location-calendar-01/events?after=42&wait_ms=30000',
    ))).toEqual({
      sessionId: 'osa_location-calendar-01',
      after: 42,
      waitMs: 30_000,
    })
  })

  it('defaults to an immediate read', () => {
    expect(parseSessionEventsRequest(new URL(
      'http://127.0.0.1/v1/sessions/osa_12345678/events?after=0',
    )).waitMs).toBe(0)
  })

  it.each([
    'http://127.0.0.1/v1/sessions/not-an-osa-session/events?after=0',
    'http://127.0.0.1/v1/sessions/osa_12345678/events',
    'http://127.0.0.1/v1/sessions/osa_12345678/events?after=-1',
    'http://127.0.0.1/v1/sessions/osa_12345678/events?after=0&wait_ms=30001',
    'http://127.0.0.1/v1/sessions/osa_12345678/events?after=0&checkpoint=7',
    'http://127.0.0.1/v1/sessions/osa_12345678/events?after=0&after=1',
  ])('rejects invalid or state-mutating-looking input: %s', value => {
    expect(() => parseSessionEventsRequest(new URL(value))).toThrow()
  })
})

describe('public user answer API', () => {
  const path = '/v1/sessions/osa_public-answer-01/answers?after=2'

  it('parses a read cursor without any action or task arguments', () => {
    expect(parseSessionAnswersRequest(new URL('http://localhost' + path)))
      .toEqual({ sessionId: 'osa_public-answer-01', after: 2 })
  })

  it.each([
    '/v1/sessions/not-a-session/answers?after=0',
    '/v1/sessions/osa_12345678/answers',
    '/v1/sessions/osa_12345678/answers?after=-1',
    '/v1/sessions/osa_12345678/answers?after=0&after=1',
    '/v1/sessions/osa_12345678/answers?after=0&task_id=T030',
    '/v1/sessions/osa_12345678/answers?after=0&wait_ms=10',
  ])('rejects invalid public output requests: %s', value => {
    expect(() => parseSessionAnswersRequest(new URL('http://localhost' + value))).toThrow()
  })

  function setup(authorized = true) {
    const readClientAnswers = vi.fn()
    const respond = vi.fn()
    const request = vi.fn()
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osSessions: { readClientAnswers, clientAnswerStreamId: () => 'runtime-1' }, osAndroid: { request } },
      authorized: () => authorized, respond,
    })
    const handle = Reflect.get(AgentClientService.prototype, 'handle') as (
      this: unknown, request: unknown, response: unknown,
    ) => Promise<void>
    return { readClientAnswers, respond, request,
      read: () => handle.call(client, { method: 'GET', url: path }, {}) }
  }

  it('delivers the ordinary public answer body without activating Android or the model', async () => {
    const { readClientAnswers, respond, request, read } = setup()
    const body = { protocol: CLIENT_ANSWERS_PROTOCOL, stream_id: 'runtime-1',
      session_id: 'osa_public-answer-01', after: 2, event_seq: 3,
      earliest_event_seq: 1, complete: true, truncated: false,
      answers: [{ event_seq: 3, source_event_seq: 24, text: '酒店接驳约 19 分钟。', interrupted: false }] }
    readClientAnswers.mockResolvedValue(body)
    await read()
    expect(respond).toHaveBeenCalledWith(expect.anything(), 200, body)
    expect(readClientAnswers).toHaveBeenCalledWith('osa_public-answer-01', 2)
    expect(request).not.toHaveBeenCalled()
  })

  it('requires the normal Client API authentication before reading any answer', async () => {
    const { readClientAnswers, respond, request, read } = setup(false)
    await read()
    expect(respond).toHaveBeenCalledWith(expect.anything(), 401, { error: 'UNAUTHORIZED' })
    expect(readClientAnswers).not.toHaveBeenCalled()
    expect(request).not.toHaveBeenCalled()
  })

  it('reports missing sessions and lost cursors without creating a Session', async () => {
    const { readClientAnswers, respond, request, read } = setup()
    readClientAnswers.mockResolvedValueOnce(undefined)
    await read()
    expect(respond).toHaveBeenLastCalledWith(expect.anything(), 404, {
      error: 'SESSION_NOT_FOUND', protocol: CLIENT_ANSWERS_PROTOCOL, stream_id: 'runtime-1',
    })
    readClientAnswers.mockRejectedValueOnce(new ClientEventCursorError(1))
    await read()
    expect(respond).toHaveBeenLastCalledWith(expect.anything(), 409, { error: 'CURSOR_AHEAD', event_seq: 1 })
    expect(request).not.toHaveBeenCalled()
  })
})

describe('public notification delivery API', () => {
  it('reads a complete empty receipt stream without Android, inference or session loading', async () => {
    const feed = new ClientDeliveryFeed()
    const respond = vi.fn()
    const android = { request: vi.fn() }
    const readClientDeliveries = vi.fn((after: number) => feed.read(after))
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osSessions: { readClientDeliveries }, osAndroid: android }, authorized: () => true, respond,
    })
    const handle = Reflect.get(AgentClientService.prototype, 'handle') as (this: unknown, request: IncomingMessage, response: ServerResponse) => Promise<void>
    const response = {} as ServerResponse
    await handle.call(client, { method: 'GET', url: '/v1/deliveries?after=0' } as IncomingMessage, response)
    expect(respond).toHaveBeenCalledWith(response, 200, expect.objectContaining({ protocol: CLIENT_DELIVERIES_PROTOCOL,
      stream_id: feed.streamId, complete: true, truncated: false, events: [] }))
    expect(android.request).not.toHaveBeenCalled()
    await handle.call(client, { method: 'GET', url: '/v1/deliveries?after=1' } as IncomingMessage, response)
    expect(respond).toHaveBeenLastCalledWith(response, 409, { error: 'CURSOR_AHEAD', event_seq: 0 })
    await handle.call(client, { method: 'GET', url: '/v1/deliveries?after=-1' } as IncomingMessage, response)
    expect(respond).toHaveBeenLastCalledWith(response, 400, { error: 'INVALID_DELIVERIES_REQUEST' })
  })

  it('rejects ambiguous cursors and does not add private diagnostics parameters', () => {
    expect(parseDeliveriesRequest(new URL('http://localhost/v1/deliveries'))).toBe(0)
    for (const query of ['after=1&after=2', 'after=01', 'after=9007199254740992', 'after=0&include_tools=true']) {
      expect(() => parseDeliveriesRequest(new URL('http://localhost/v1/deliveries?' + query))).toThrow()
    }
  })
})

describe('HTTP clear isolates memory and tasks through the shared runtime boundary', () => {
  let root: string | undefined
  afterEach(() => {
    if (root !== undefined) rmSync(root, { recursive: true, force: true })
    root = undefined
  })

  function setup() {
    root = mkdtempSync(join(tmpdir(), 'osnative-client-clear-'))
    const inFlight = new Map<string, Promise<void>>()
    const memory = Object.assign(Object.create(LongTermMemoryService.prototype), {
      root, config: { enabled: true }, inFlight,
      ctx: { logger: { info: vi.fn() } },
    }) as LongTermMemoryService
    const tasks = Object.assign(Object.create(SessionTaskService.prototype), {
      store: new SessionTaskStore(join(root, 'tasks')),
      activation: { clear: vi.fn() },
      rolling: new RollingPollStore(join(root, 'tasks/current/rolling-polls.json'), 'standard'),
    }) as SessionTaskService
    const dispose = vi.fn(async () => undefined)
    const sessions = Object.assign(Object.create(QuerySessionService.prototype), {
      ctx: { osMemory: memory, osTasks: tasks }, reloadTail: Promise.resolve(),
      handles: new Map([['osa_old', { dispose }]]), ownedSessions: new Set(['osa_old']),
      queues: new Map(), replayAfter: new Map(), preparedClientRoutes: new Map(),
      clientEvents: { clear: vi.fn() }, clientAnswers: new ClientUserAnswerFeed(), clientDeliveries: new ClientDeliveryFeed(), assistantRouter: { clear: vi.fn() },
    }) as QuerySessionService
    const respond = vi.fn()
    const client = Object.assign(Object.create(AgentClientService.prototype), {
      ctx: { osSessions: sessions, osMemory: memory, osTasks: tasks,
        osAndroid: { request: vi.fn(async () => ({ body: { ok: true, session_count: 0 } })) } },
      authorized: () => true, respond,
    })
    const handle = Reflect.get(AgentClientService.prototype, 'handle') as (
      this: unknown, request: unknown, response: unknown,
    ) => Promise<void>
    const control = (operation: string) => handle.call(client, Object.assign(
      Readable.from([Buffer.from(JSON.stringify({ operation }))]),
      { method: 'POST', url: '/v1/control' },
    ), {})
    const entry = (recap: string) => formatRecapEntry({
      recordedAt: '2026-09-09T00:00:00.000Z', sessionId: 'osa_old', turn: 1, recap,
    })
    return { memory, tasks, inFlight, sessions, respond, dispose, control, entry }
  }

  it('settles old recaps before acknowledging clear and keeps the archive out of recall', async () => {
    const { memory, inFlight, sessions, respond, dispose, control, entry } = setup()
    const previousStream = sessions.clientAnswerStreamId()
    const previousDeliveryStream = sessions.clientDeliveryStreamId()
    const file = join(root!, MEMORY_FILE)
    writeFileSync(file, entry('- Old experiment answer.'))
    let release!: () => void
    const pending = (async () => {
      await new Promise<void>(resolve => { release = resolve })
      appendFileSync(file, entry('- Late old experiment answer.'))
      inFlight.delete('osa_old:1')
    })()
    inFlight.set('osa_old:1', pending)
    const request = control('clear')
    await vi.waitFor(() => expect(dispose).toHaveBeenCalledOnce())
    // A concurrent UI clear must join the same pending boundary.
    const uiClear = sessions.clearActive()
    expect(respond).not.toHaveBeenCalled()
    release()
    await Promise.all([request, uiClear])
    expect(dispose).toHaveBeenCalledOnce()
    expect(respond).toHaveBeenCalledWith(expect.anything(), 200, expect.objectContaining({
      memory: { enabled: true, entry_count: 0, pending_recaps: 0 },
      user_answer_api: CLIENT_ANSWERS_PROTOCOL, user_answer_stream_id: sessions.clientAnswerStreamId(),
    }))
    expect(sessions.clientAnswerStreamId()).not.toBe(previousStream)
    expect(sessions.clientDeliveryStreamId()).not.toBe(previousDeliveryStream)
    const archives = readdirSync(join(root!, MEMORY_ARCHIVE_DIR))
    expect(archives).toHaveLength(1)
    expect(readFileSync(join(root!, MEMORY_ARCHIVE_DIR, archives[0]!), 'utf8')).toContain('Late old experiment answer.')
    expect(existsSync(file)).toBe(false)
    expect(memory.readSections()).toEqual([])
    writeFileSync(file, entry('- Current experiment fact.'))
    expect(memory.readSections().map(section => section.body)).toEqual(['- Current experiment fact.'])
  })

  it('does not return clear success when memory cannot be archived', async () => {
    const { control, respond, entry } = setup()
    writeFileSync(join(root!, MEMORY_FILE), entry('- Old experiment answer.'))
    writeFileSync(join(root!, MEMORY_ARCHIVE_DIR), 'This path is not a directory.')
    await expect(control('clear')).rejects.toThrow()
    expect(respond).not.toHaveBeenCalled()
    expect(readFileSync(join(root!, MEMORY_FILE), 'utf8')).toContain('Old experiment answer.')
  })

  it('reports zero active-workspace tasks only after archiving open and closed records', async () => {
    const { tasks, control, respond } = setup()
    const open = tasks.store.create('osa_task-clear-01', 'open', { title: 'Open task', summary: 'Waiting', markdown: 'Old work' })
    tasks.store.create('osa_task-clear-01', 'closed', { title: 'Closed task', summary: 'Done', markdown: 'Old work', status: 'completed' })
    expect(tasks.status()).toMatchObject({ task_count: 2, open_task_count: 1 })
    await control('clear')
    expect(respond).toHaveBeenCalledWith(expect.anything(), 200, expect.objectContaining({
      tasks: { protocol: 'osnative-task-store-v1', task_count: 0, open_task_count: 0 },
    }))
    expect(() => tasks.store.read(open.task_id)).toThrow()
    expect(readdirSync(join(root!, 'tasks/archive'))).toHaveLength(1)
  })

  it('does not acknowledge clear when task files cannot be archived', async () => {
    const { tasks, control, respond } = setup()
    const task = tasks.store.create('osa_task-clear-01', 'open', { title: 'Open task', summary: 'Waiting', markdown: 'Old work' })
    writeFileSync(join(root!, 'tasks/archive'), 'Not a directory')
    await expect(control('clear')).rejects.toThrow()
    expect(respond).not.toHaveBeenCalled()
    expect(tasks.store.read(task.task_id).markdown).toBe('Old work')
  })

  it('does not clear memory when the user only activates the agent', async () => {
    const { control, memory, entry } = setup()
    writeFileSync(join(root!, MEMORY_FILE), entry('- Existing user memory.'))
    await control('enable')
    expect(memory.readSections()[0]!.body).toContain('Existing user memory.')
  })
})
