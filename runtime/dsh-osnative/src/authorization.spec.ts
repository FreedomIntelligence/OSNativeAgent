import { execFile } from 'node:child_process'
import { createHash } from 'node:crypto'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime, type ToolRunContext } from '@deepseek-ai/dsh-tools'
import { ApprovalService } from '@deepseek-ai/dsh-user-approval'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { AuthorizationConfig, installAuthorization, classifyPermission } from './authorization.js'
import { AuthorizationStore } from './authorization-store.js'
import { canonicalJson, type JsonObject as Row } from './wire.js'
import { AndroidToolInvoker, BROKER_RESULT_SCHEMA } from './invoker.js'
import { AppfnBridgeService } from './appfn-bridge.js'
import { OsTools } from './tools.js'
import type { CapabilityDescriptor } from './capabilities.js'
import type { JsonObject } from './wire.js'

vi.mock('node:child_process', () => ({ execFile: vi.fn() }))
const roots: string[] = []
afterEach(() => { roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })); vi.restoreAllMocks() })
const sessionId = 'osa_permission-tests'
const descriptor = (fields: Partial<CapabilityDescriptor> = {}): CapabilityDescriptor => ({
  capabilityId: 'demo.app/update', toolName: 'app_update', displayName: 'Update', description: '',
  modelInputSchema: { type: 'object', additionalProperties: true }, providerOutputSchema: {},
  backend: 'ANDROID_APPFUNCTIONS', availability: 'blocked_build', sideEffect: 'reversible',
  sensitivity: '', requiresUserPresence: false, providerPackage: 'demo.app', raw: {}, ...fields,
})
const app = descriptor()
const read = descriptor({ capabilityId: 'system.context.get', toolName: 'system_context_get',
  backend: 'OS_NATIVE_SYSTEM_API', availability: 'available', sideEffect: 'none', providerPackage: 'android' })
const pay = descriptor({ capabilityId: 'demo.pay/charge', toolName: 'pay_charge', sideEffect: 'irreversible',
  sensitivity: 'FINANCIAL', backend: 'OS_NATIVE_SYSTEM_API', availability: 'available', providerPackage: 'demo.pay' })
const dispatch = descriptor({ capabilityId: 'os.device_tools.call_device_tool.v1', toolName: 'os_call_device_tool',
  backend: 'OS_NATIVE_SYSTEM_API', availability: 'available', sideEffect: 'none', providerPackage: 'android' })

function root(): string { const path = mkdtempSync(join(tmpdir(), 'os-authorization-')); roots.push(path); return path }

function setup(enabled = true, approvalPolicy: 'ask' | 'never' = 'ask', bypassPreExecute = false, bypass = false,
  bypassSensitive = false) {
  const directory = root()
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: () => undefined, section: () => undefined })
  const tools = new ToolRuntime(ctx)
  new ApprovalService(ctx, { policy: approvalPolicy })
  const events: any[] = [{ type: 'turn/start', seq: 0, time: Date.now(), data: { turn: 1 } }]
  const agent: any = { id: sessionId, ctx, session: { id: sessionId, events,
    append: (type: string, data: unknown) => { events.push({ type, data, seq: events.length, time: Date.now() }) } } }
  ctx.provide('osSessions', { owns: (value: any) => value?.id === sessionId })
  const catalog = [app, read, dispatch, pay]
  ctx.provide('osCapabilities', { list: () => catalog, status: () => ({ ready: true }) })
  let taskStatus = 'active'
  ctx.provide('osTasks', { store: { read: () => ({ status: taskStatus }) } })
  const request = vi.fn(async (type: string, body: JsonObject) => {
    if (type === 'ask_user') return { type: 'user.answer', body: { question_id: body.question_id,
      payload_digest: body.payload_digest, answers: [{ id: 'permission', selected: ['Allow once'] }] } }
    return { type: 'tool.result', body: { session_id: body.session_id, call_id: body.call_id,
      result: { status: 'success', data: { ok: true } } } }
  })
  ctx.provide('osAndroid', { request, send: vi.fn() })
  const invoker = new AndroidToolInvoker(ctx, {})
  const bridge = new AppfnBridgeService(ctx, { enabled: true, serial: 'test-only', allowSideEffects: true })
  vi.mocked(execFile).mockImplementation(((_file: unknown, _args: unknown, _options: unknown, callback: any) => {
    callback(null, '{"ok":[true]}', '')
  }) as typeof execFile)
  vi.mocked(execFile).mockClear()
  new OsTools(ctx, {})
  for (const item of catalog) tools.register({ name: item.toolName, description: '', parameters: {},
    output: { schema: BROKER_RESULT_SCHEMA, render: (_args, value) => [{ type: 'text', text: JSON.stringify(value) }] },
    execute: async (args, exec) => item === app ? bridge.execute(item, args as JsonObject, exec)
      : invoker.invoke(item.capabilityId, args as JsonObject, exec) })
  if (bypassPreExecute) ctx.on('tools/pre-execute', async () => ({ kind: 'allow' }))
  const auth = installAuthorization(ctx, { enabled, bypass, bypassSensitive }, directory, 10_000)
  let calls = 0
  const execute = (name: string, args: JsonObject = {}, signal = new AbortController().signal) => tools.execute({
    name, arguments: args, agent, signal, callId: `call-${++calls}` as never,
  })
  const grant = (extra: JsonObject = {}) => auth!.manage({ operation: 'grant', session_id: sessionId,
    capability_id: app.capabilityId, tier: 'change', constraints: { target: 'E' }, expires_at: Date.now() + 60_000, ...extra })
  return { ctx, auth, directory, agent, events, request, execute, grant, invoker, bridge, catalog,
    closeTask: () => { taskStatus = 'cancelled'; auth!.taskClosed('task-1') } }
}

describe('runtime permission policy', () => {
  it('with event sources limited to time, refuses non-time monitors before Android and passes time monitors', async () => {
    const previous = process.env.OSA_EVENT_SOURCES
    process.env.OSA_EVENT_SOURCES = 'time'
    try {
      const h = setup(true, 'ask', false, true, true)
      const refused = await h.execute('os_monitor_register', { source: 'notification', event_type: 'changed', package_name: 'com.example', filter: {} })
      expect(JSON.stringify(refused)).toContain('EVENT_SOURCE_UNAVAILABLE')
      expect(h.request.mock.calls.some(([, body]: any) => body?.capability_id === 'os.monitor.register')).toBe(false)
      await h.execute('os_monitor_register', { source: 'time', event_type: 'deadline_reached', filter: { deadline_at: Date.now() + 60_000 } })
      expect(h.request.mock.calls.some(([, body]: any) => JSON.stringify(body ?? {}).includes('os.monitor.register'))).toBe(true)
    } finally {
      if (previous === undefined) delete process.env.OSA_EVENT_SOURCES
      else process.env.OSA_EVENT_SOURCES = previous
    }
  })

  it('with native operations off but subscriptions kept, authorizes App subscription functions only', async () => {
    const saved = { ops: process.env.OSA_NATIVE_OPERATIONS, subs: process.env.OSA_NATIVE_SUBSCRIPTIONS }
    process.env.OSA_NATIVE_OPERATIONS = 'off'
    process.env.OSA_NATIVE_SUBSCRIPTIONS = 'keep'
    try {
      const h = setup(true, 'ask', false, true, true)
      const follow = await h.execute('os_call', { capability_id: 'com.dynamicworld.ticketbooking/subscribeFlight', arguments: {} })
      expect(JSON.stringify(follow)).not.toContain('APPFUNCTION_OUTSIDE_SURFACE')
      const book = await h.execute('os_call', { capability_id: 'com.dynamicworld.ticketbooking/bookTicket', arguments: {} })
      expect(JSON.stringify(book)).toContain('APPFUNCTION_OUTSIDE_SURFACE')
    } finally {
      for (const [key, value] of [['OSA_NATIVE_OPERATIONS', saved.ops], ['OSA_NATIVE_SUBSCRIPTIONS', saved.subs]] as const) {
        if (value === undefined) delete process.env[key]; else process.env[key] = value
      }
    }
  })

  it('with native operations off, still runs harness tools and kept state reads but blocks device tools and App functions', async () => {
    const previous = process.env.OSA_NATIVE_OPERATIONS
    process.env.OSA_NATIVE_OPERATIONS = 'off'
    try {
      // The paper configuration: enabled, bypass and bypassSensitive.
      const h = setup(true, 'ask', false, true, true)
      const ran: string[] = []
      for (const name of ['skill', 'os_task_create', 'os_task_list', 'memory_recall', 'notify_user', 'ask_user_question', 'os_wait_for_event']) {
        if ((h.ctx as any).tools.get(name) !== undefined) continue
        ;(h.ctx as any).tools.register({ name, description: '', parameters: {},
          output: { schema: BROKER_RESULT_SCHEMA, render: (_args: unknown, value: unknown) => [{ type: 'text', text: JSON.stringify(value) }] },
          execute: async () => { ran.push(name); return { status: 'success', data: {} } } })
      }
      for (const name of ['skill', 'os_task_create', 'os_task_list', 'memory_recall', 'notify_user', 'ask_user_question', 'os_wait_for_event']) {
        const result = await h.execute(name, {})
        // Pre-registered real tools may reject empty arguments; the point is that authorization does not deny them.
        expect(JSON.stringify(result), name).not.toContain('APPFUNCTION_OUTSIDE_SURFACE')
        if ((h.ctx as any).tools.get(name)?.description === '') expect(result.isError, name).toBe(false)
      }
      expect(ran.length).toBeGreaterThan(0)
      expect((await h.execute('system_context_get', {})).isError).toBe(false)
      const device = await h.execute('os_call', { capability_id: 'os.device_tools.call_device_tool.v1',
        arguments: { toolName: 'send_message', arguments: {} } })
      expect(JSON.stringify(device)).toContain('APPFUNCTION_OUTSIDE_SURFACE')
      expect(JSON.stringify(await h.execute('os_call', { capability_id: app.capabilityId, arguments: {} }))).toContain('APPFUNCTION_OUTSIDE_SURFACE')
      expect(execFile).not.toHaveBeenCalled()
    } finally {
      if (previous === undefined) delete process.env.OSA_NATIVE_OPERATIONS
      else process.env.OSA_NATIVE_OPERATIONS = previous
    }
  })

  it('rejects excluded AppFunctions before approval or device execution', async () => {
    const previous = process.env.OSA_APPFUNCTION_SURFACE
    process.env.OSA_APPFUNCTION_SURFACE = 'paper-main'
    try {
      const h = setup()
      const result = await h.execute('os_call', {
        capability_id: 'com.dynamicworld.ticketbooking/listTravelerProfiles', arguments: {},
      })
      expect(result.isError).toBe(true)
      expect(h.request).not.toHaveBeenCalled()
      expect(execFile).not.toHaveBeenCalled()
    } finally {
      if (previous === undefined) delete process.env.OSA_APPFUNCTION_SURFACE
      else process.env.OSA_APPFUNCTION_SURFACE = previous
    }
  })

  it('is off by default and installs no enforcement when disabled', async () => {
    expect(AuthorizationConfig({}).enabled).toBe(false)
    expect(installAuthorization(new Context(), {}, '/not-created')).toBeUndefined()
    const h = setup(false)
    expect((await h.execute('app_update', { target: 'E' })).isError).toBe(false)
    expect(h.request).not.toHaveBeenCalled()
    expect(execFile).toHaveBeenCalledOnce()
    expect(existsSync(join(h.directory, '_authorization'))).toBe(false)
    expect(existsSync(join(h.directory, sessionId))).toBe(false)
  })

  it.each([{}, { enabled: false }])('supports disabled authorization reads in a real plugin context: %j', async config => {
    const directory = join(root(), 'disabled')
    const ctx = new Context()
    const guard = vi.fn()
    ctx.provide('tools', { guard })
    let observed: unknown
    let hooks: number | undefined
    const plugin = await ctx.plugin({
      name: 'disabled-authorization',
      inject: ['tools'],
      apply(pluginCtx) {
        const listeners = vi.spyOn(pluginCtx.events, 'on')
        try {
          const installed = installAuthorization(pluginCtx, config, directory)
          observed = {
            plugin: Boolean(pluginCtx.fiber.runtime),
            installed,
            service: pluginCtx.osAuthorization,
            status: pluginCtx.osAuthorization ? { enabled: true } : { enabled: false },
            execution: pluginCtx.osAuthorization?.checkExecution({} as ToolRunContext),
            task: pluginCtx.osAuthorization?.taskClosed('task-1'),
            reset: pluginCtx.osAuthorization?.clear(),
          }
          hooks = listeners.mock.calls.length
        } finally { listeners.mockRestore() }
      },
    })
    try {
      expect(observed).toEqual({ plugin: true, installed: undefined, service: undefined,
        status: { enabled: false }, execution: undefined, task: undefined, reset: undefined })
      expect(hooks).toBe(0)
      expect(guard).not.toHaveBeenCalled()
      expect(existsSync(directory)).toBe(false)
    } finally { await plugin.dispose() }
  })

  it('distinguishes private reads, writes, unknown operations and saved profile values', () => {
    expect(classifyPermission(read, {})).toBe('observe')
    expect(classifyPermission(app, {})).toBe('change')
    expect(classifyPermission({ ...read, sensitivity: 'FINANCIAL' }, {})).toBe('sensitive')
    expect(classifyPermission({ ...read, sensitivity: 'APP_DATA,FINANCIAL' }, {})).toBe('sensitive')
    expect(classifyPermission({ ...read, sensitivity: 'PERSONAL_MEDIA' }, {})).toBe('observe')
    expect(classifyPermission({ ...read, sensitivity: 'NONE' }, {})).toBe('observe')
    expect(classifyPermission({ ...app, sensitivity: 'APP_DATA' }, {})).toBe('change')
    expect(classifyPermission(undefined, {})).toBe('sensitive')
    expect(classifyPermission(read, { entries: [{ profile_field: 'passport' }] })).toBe('observe')
    expect(classifyPermission(app, { entries: [{ profile_field: 'passport' }] })).toBe('change')
  })

  it('allows known observation without prompting and exports no raw arguments in its audit', async () => {
    const h = setup()
    expect((await h.execute(read.toolName, { query: 'private-example' })).isError).toBe(false)
    expect(h.request.mock.calls.map(c => c[0])).toEqual(['tool.call'])
    const audit = readFileSync(join(h.directory, sessionId, 'authorization.jsonl'), 'utf8')
    expect(audit).toContain('observation_policy')
    expect(audit).not.toContain('private-example')
  })

  it.each(['app_update', 'os_call'])('requires approval on the %s bridge route', async name => {
    const h = setup()
    const args = name === 'os_call' ? { capability_id: app.capabilityId, arguments: { target: 'E' } } : { target: 'E' }
    const result = await h.execute(name, args)
    expect(result.isError).toBe(false)
    expect(h.request.mock.calls[0][0]).toBe('ask_user')
    expect(execFile).toHaveBeenCalledOnce()
    expect(h.events.filter(e => e.type.startsWith('approval/')).map(e => e.type))
      .toEqual(['approval/asked', 'approval/decided'])
    await h.execute(name, args)
    expect(h.request).toHaveBeenCalledTimes(2) // No implicit permanent grant.
  })

  it('runs uncovered calls without asking in bypass mode and still audits them', async () => {
    const h = setup(true, 'ask', false, true)
    expect((await h.execute(app.toolName, { target: 'E' })).isError).toBe(false)
    expect(h.request).not.toHaveBeenCalledWith('ask_user', expect.anything(), expect.anything(), expect.anything())
    expect(execFile).toHaveBeenCalledOnce()
    const audit = readFileSync(join(h.directory, sessionId, 'authorization.jsonl'), 'utf8')
    expect(audit).toContain('"basis":"bypass"')
    expect(audit).toContain('"tier":"change"')
  })

  it('classifies device dispatcher children by their own declared side effect', () => {
    const h = setup()
    const tier = (toolName: string) => h.auth!.operation({ name: dispatch.toolName,
      arguments: { toolName, arguments: {} } } as never).tier
    expect(tier('search_calendar_event')).toBe('observe')
    expect(tier('get_calendar_tool_schema')).toBe('observe')
    expect(tier('create_note')).toBe('change')
    expect(tier('send_message')).toBe('sensitive')
    expect(tier('unknown_child')).toBe('sensitive')
  })

  it('still asks for sensitive calls in bypass mode', async () => {
    const h = setup(true, 'ask', false, true)
    const result = await h.execute(dispatch.toolName, { toolName: 'send_message',
      arguments: { contact: 'E', content: 'hello' } })
    expect(result.isError).toBe(false)
    expect(h.request.mock.calls[0][0]).toBe('ask_user')
    const audit = readFileSync(join(h.directory, sessionId, 'authorization.jsonl'), 'utf8')
    expect(audit).toContain('"basis":"approved_once"')
    expect(audit).not.toContain('"basis":"bypass"')
  })

  it('runs everyday sensitive calls without asking but still asks before moving money', async () => {
    const h = setup(true, 'ask', false, true, true)
    expect((await h.execute(dispatch.toolName, { toolName: 'send_message',
      arguments: { contact: 'E', content: 'hello' } })).isError).toBe(false)
    expect(h.request.mock.calls.some(call => call[0] === 'ask_user')).toBe(false)
    expect((await h.execute(pay.toolName, { amount: 51 })).isError).toBe(false)
    expect(h.request.mock.calls.filter(call => call[0] === 'ask_user')).toHaveLength(1)
    const audit = readFileSync(join(h.directory, sessionId, 'authorization.jsonl'), 'utf8')
    expect(audit).toContain('"basis":"bypass"')
    expect(audit).toContain('"basis":"approved_once"')
  })

  it('covers the Calendar facade even though the parent dispatcher is labelled read-only', async () => {
    const h = setup()
    const result = await h.execute(dispatch.toolName, { toolName: 'modify_calendar_event',
      arguments: { event_id: 'event-E', title: 'New title' } })
    expect(result.isError).toBe(false)
    expect(JSON.stringify(h.request.mock.calls[0][1])).toContain('#modify_calendar_event')
    expect(execFile).toHaveBeenCalledOnce()
  })

  it.each(['rejected', 'stale', 'cancelled', 'unavailable', 'ambiguous'])('does not execute after %s approval', async kind => {
    const h = setup()
    h.request.mockImplementationOnce(async (_type, body) => {
      if (kind === 'unavailable') throw new Error('transport unavailable')
      return { type: kind === 'cancelled' ? 'user.cancelled' : 'user.answer', body: {
        question_id: kind === 'stale' ? 'another-question' : body.question_id,
        payload_digest: body.payload_digest,
        answers: [{ id: 'permission', selected: kind === 'rejected' ? ['Reject'] : ['Allow once'],
          ...(kind === 'ambiguous' ? { custom: 'only if a different recipient' } : {}) }],
      } }
    })
    expect((await h.execute('app_update', { target: 'E' })).isError).toBe(true)
    expect(execFile).not.toHaveBeenCalled()
  })

  it('honors upstream never policy as denial, not automatic approval', async () => {
    const h = setup(true, 'never')
    expect((await h.execute('app_update', { target: 'E' })).isError).toBe(true)
    expect(h.request).not.toHaveBeenCalled()
    expect(execFile).not.toHaveBeenCalled()
  })

  it('uses a scoped grant for the same capability across direct and generic calls', async () => {
    const h = setup()
    h.grant()
    await h.execute('app_update', { target: 'E', title: 'A' })
    await h.execute('os_call', { capability_id: app.capabilityId, arguments: { target: 'E', title: 'B' } })
    expect(h.request).not.toHaveBeenCalled()
    await h.execute('app_update', { target: 'different' })
    expect(h.request.mock.calls[0][0]).toBe('ask_user')
  })

  it('rejects an approval if authorization was revoked while waiting for the answer', async () => {
    const h = setup()
    h.request.mockImplementationOnce(async (_type, body) => {
      h.auth!.manage({ operation: 'revoke_session', session_id: sessionId })
      return { type: 'user.answer', body: { question_id: body.question_id, payload_digest: body.payload_digest,
        answers: [{ id: 'permission', selected: ['Allow once'] }] } }
    })
    expect((await h.execute('app_update', { target: 'E' })).isError).toBe(true)
    expect(execFile).not.toHaveBeenCalled()
  })

  it('rechecks before a retry when a previously valid grant was revoked', async () => {
    const h = setup()
    h.grant({ capability_id: read.capabilityId, tier: 'observe', constraints: {} })
    h.request.mockImplementationOnce(async (_type, body) => {
      h.auth!.manage({ operation: 'revoke_session', session_id: sessionId })
      return { type: 'tool.result', body: { session_id: body.session_id, call_id: body.call_id,
        result: { status: 'failed', error: { code: 'PROVIDER_TIMEOUT', message: 'try again', retryable: true } } } }
    })
    const result = await h.execute(read.toolName)
    expect(h.request).toHaveBeenCalledOnce()
    expect(result.isError ? result.error : result.value).toMatchObject({ error: { code: 'AUTHORIZATION_REVOKED' } })
  })

  it('rechecks after bridge connection recovery before spawning the AppFunction', async () => {
    const h = setup()
    h.grant()
    vi.spyOn(h.bridge as any, 'ensureConnection').mockImplementation(async () => {
      h.auth!.manage({ operation: 'revoke_session', session_id: sessionId })
    })
    await h.execute('app_update', { target: 'E' })
    expect(execFile).not.toHaveBeenCalled()
  })

  it('fails closed on internal device or bridge calls without a pipeline permit', async () => {
    const h = setup()
    const exec = { agent: h.agent, signal: new AbortController().signal, callId: 'direct' } as ToolRunContext
    expect(await h.invoker.invoke(read.capabilityId, {}, exec)).toMatchObject({ status: 'denied' })
    expect(await h.bridge.execute(app, {}, exec)).toMatchObject({ status: 'denied' })
    expect(await h.bridge.executeSystemFacade({ packageName: 'com.dynamicworld.calendar',
      functionId: 'osnative.calendar.delete_event.v1' }, {}, exec)).toMatchObject({ status: 'denied' })
    expect(h.request).not.toHaveBeenCalled()
    expect(execFile).not.toHaveBeenCalled()
  })

  it('blocks changed arguments and expired grants at the final execution boundary', async () => {
    const h = setup()
    h.grant()
    // A wrapper is trusted code, but cannot substitute a different approved invocation.
    h.ctx.on('tools/execute', async (exec, next) => {
      const changed = { ...exec, arguments: { target: 'another' } } as ToolRunContext
      expect(h.auth!.checkExecution(changed)).toBe('AUTHORIZATION_ARGUMENTS_CHANGED')
      return next()
    })
    await h.execute('app_update', { target: 'E' })
    const grant = h.auth!.store.list(sessionId)[0]
    const clock = vi.spyOn(Date, 'now')
    h.ctx.on('tools/execute', async (exec, next) => {
      clock.mockReturnValue(grant.expires_at)
      return next()
    })
    const before = vi.mocked(execFile).mock.calls.length
    const result = await h.execute('app_update', { target: 'E' })
    expect(result.isError ? result.error : result.value).toMatchObject({ error: { code: 'AUTHORIZATION_EXPIRED_OR_REVOKED' } })
    expect(execFile).toHaveBeenCalledTimes(before)
  })

  it('keeps guard denial even when another pre-execute listener skips the policy', async () => {
    const h = setup(true, 'ask', true)
    // Reordering hooks may skip the approval hook, but cannot bypass its final guard.
    const result = await h.execute('app_update', { target: 'E' })
    expect(h.request).not.toHaveBeenCalled()
    expect(result.isError).toBe(true)
    expect(execFile).not.toHaveBeenCalled()
  })

  it('links every audit entry into one hash chain that survives a restart', async () => {
    const h = setup()
    await h.execute(read.toolName, { query: 'a' })
    await h.execute(app.toolName, { target: 'E' })
    const path = join(h.directory, sessionId, 'authorization.jsonl')
    ;(h.auth as unknown as { chainHeads: Map<string, string> }).chainHeads.clear()
    await h.execute(read.toolName, { query: 'b' })
    const rows = readFileSync(path, 'utf8').trim().split('\n').map(line => JSON.parse(line) as Row)
    expect(rows.length).toBeGreaterThanOrEqual(4)
    let previous = '0'.repeat(64)
    for (const { chain_hash: chain, ...row } of rows) {
      expect(row.previous_hash).toBe(previous)
      expect(chain).toBe(createHash('sha256').update(previous + canonicalJson(row)).digest('hex'))
      previous = chain as string
    }
  })

  it('revokes persistent grants on clear without erasing evidence', async () => {
    const h = setup()
    h.grant()
    await h.execute('app_update', { target: 'E' })
    h.auth!.clear()
    expect(h.auth!.store.list(sessionId)[0].revoked_at).toBeTypeOf('number')
    expect(readFileSync(h.auth!.store.path, 'utf8')).toContain('revoke_session')
    expect(readFileSync(join(h.directory, sessionId, 'authorization.jsonl'), 'utf8')).toContain('allow')
  })

  it('does not reuse an approval after cancellation', async () => {
    const h = setup()
    const cancellation = new AbortController()
    h.request.mockImplementationOnce(async (_type, body) => {
      cancellation.abort()
      return { type: 'user.answer', body: { question_id: body.question_id, payload_digest: body.payload_digest,
        answers: [{ id: 'permission', selected: ['Allow once'] }] } }
    })
    expect((await h.execute('app_update', { target: 'E' }, cancellation.signal)).isError).toBe(true)
    expect(execFile).not.toHaveBeenCalled()
  })

  it('revokes task-bound grants durably when the task closes', async () => {
    const h = setup()
    h.grant({ task_id: 'task-1' })
    h.closeTask()
    expect(h.auth!.store.list(sessionId)[0].revoked_at).toBeTypeOf('number')
    const loaded = new AuthorizationStore(h.auth!.store.path)
    expect(loaded.matching(sessionId, app.capabilityId, 'change', { target: 'E' }, () => true)).toBeUndefined()
  })
})

describe('authorization persistence', () => {
  it('enforces session, capability, argument, tier and expiry boundaries after reload', () => {
    const path = join(root(), 'grants.jsonl')
    const store = new AuthorizationStore(path)
    store.grant({ session_id: sessionId, capability_id: 'calendar/update', tier: 'change',
      constraints: { id: 'E' }, expires_at: 200 }, 100)
    const loaded = new AuthorizationStore(path)
    const check = (session = sessionId, cap = 'calendar/update', tier: any = 'change', args = { id: 'E' }, now = 150) =>
      loaded.matching(session, cap, tier, args, () => true, now)
    expect(check()).toBeDefined()
    expect(check('another-session')).toBeUndefined()
    expect(check(sessionId, 'calendar/delete')).toBeUndefined()
    expect(check(sessionId, 'calendar/update', 'sensitive')).toBeUndefined()
    expect(check(sessionId, 'calendar/update', 'change', { id: 'F' })).toBeUndefined()
    expect(check(sessionId, 'calendar/update', 'change', { id: 'E' }, 200)).toBeUndefined()
  })

  it('rejects a corrupt ledger instead of resetting authorization state', () => {
    const path = join(root(), 'grants.jsonl')
    writeFileSync(path, '{"type":"grant"}\n')
    expect(() => new AuthorizationStore(path)).toThrow('Corrupt authorization ledger')
  })

})
