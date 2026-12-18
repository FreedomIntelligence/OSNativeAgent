import { afterEach, describe, expect, it, vi } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import { SkillRegistry, isModelInvocable } from '@deepseek-ai/dsh-skill'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { surfaceAllows, searchSurfaceCatalog } from './appfunction-surface.js'
import { AndroidToolInvoker } from './invoker.js'
import {
  EVENT_SUBSCRIPTION_APPFUNCTIONS, KEEP_SUBSCRIPTIONS_GUIDANCE, nativeOperationsGuidance, nativeSubscriptions,
  installNativeOperationsAblation, KEPT_WITHOUT_NATIVE_OPERATIONS, nativeOperationAllowed, nativeOperations,
  nativeOperationsMetadata, NO_NATIVE_OPERATIONS_GUIDANCE, SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS,
} from './native-operations.js'

const BLOCKED = [
  'com.dynamicworld.ticketbooking/bookTicket',
  'os.device_tools.call_device_tool.v1',
  'os.device_tools.get_calendar_tool_schema.v1',
  'system.notification.reply',
  'system.notification.action_invoke',
  'system.phone.call',
  'system.sms.compose',
  'system.alarm_timer.create',
  'system.clipboard.write',
  'system.file.pick',
]
const KEPT = [
  'gui.observe', 'gui.click.node', 'gui.set.text', 'gui.open.app',
  'system.context.get', 'system.notifications.list', 'system.location.get',
  'system.apps.list', 'system.app.open', 'system.personal_profile.list',
  'os.monitor.register', 'os.search_tools',
]

describe('native-operations ablation', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('is on by default and allows everything', () => {
    expect(nativeOperations({})).toBe('on')
    for (const id of [...BLOCKED, ...KEPT]) expect(nativeOperationAllowed(id, 'on')).toBe(true)
    expect(nativeOperationsMetadata()).toEqual({ mode: 'on' })
    expect(() => nativeOperations({ OSA_NATIVE_OPERATIONS: 'of' })).toThrow('OSA_NATIVE_OPERATIONS')
  })

  it('off keeps only GUI, read-only state, App opening, profile and monitors', () => {
    for (const id of BLOCKED) expect(nativeOperationAllowed(id, 'off')).toBe(false)
    for (const id of KEPT) expect(nativeOperationAllowed(id, 'off')).toBe(true)
    expect(nativeOperationAllowed('system.future.new_action', 'off')).toBe(false)
    expect(nativeOperationAllowed('os.device_tools.call_device_tool.v1#send_message', 'off')).toBe(false)
    // Harness tools are authorized under their plain tool names and stay available.
    for (const name of ['skill', 'os_task_create', 'os_task_list', 'memory_recall', 'ask_user_question', 'notify_user', 'os_wait_for_event', 'os_session_read'])
      expect(nativeOperationAllowed(name, 'off')).toBe(true)
    expect([...KEPT_WITHOUT_NATIVE_OPERATIONS].every(id => !id.includes('/') && !id.startsWith('os.device_tools'))).toBe(true)
  })

  it('off overrides every AppFunction surface through surfaceAllows', () => {
    vi.stubEnv('OSA_NATIVE_OPERATIONS', 'off')
    for (const surface of ['all', 'paper-main', 'paper-main-plus-travelers', 'none'] as const) {
      for (const id of BLOCKED) expect(surfaceAllows(id, surface)).toBe(false)
      expect(surfaceAllows('gui.observe', surface)).toBe(true)
    }
    expect(nativeOperationsMetadata()).toMatchObject({ mode: 'off', hidden_skills: SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS })
  })

  it('keeps only the App subscription functions when OSA_NATIVE_SUBSCRIPTIONS=keep', () => {
    expect(nativeSubscriptions({})).toBe('drop')
    expect(() => nativeSubscriptions({ OSA_NATIVE_SUBSCRIPTIONS: 'kept' })).toThrow('OSA_NATIVE_SUBSCRIPTIONS')
    expect(EVENT_SUBSCRIPTION_APPFUNCTIONS.size).toBe(18)
    const follow = 'com.dynamicworld.ticketbooking/subscribeFlight'
    const book = 'com.dynamicworld.ticketbooking/bookTicket'
    expect(nativeOperationAllowed(follow, 'off', 'drop')).toBe(false)
    expect(nativeOperationAllowed(follow, 'off', 'keep')).toBe(true)
    expect(nativeOperationAllowed(book, 'off', 'keep')).toBe(false)
    expect(nativeOperationAllowed('com.dynamicworld.shopping/setSavedItem', 'off', 'keep')).toBe(false)
    expect(nativeOperationAllowed('os.device_tools.call_device_tool.v1', 'off', 'keep')).toBe(false)
    // Every kept id is a member of the paper interface set, so the paper surface does not hide it.
    vi.stubEnv('OSA_NATIVE_OPERATIONS', 'off')
    vi.stubEnv('OSA_NATIVE_SUBSCRIPTIONS', 'keep')
    for (const id of EVENT_SUBSCRIPTION_APPFUNCTIONS) expect(surfaceAllows(id, 'paper-main-plus-travelers'), id).toBe(true)
    expect(surfaceAllows(book, 'paper-main-plus-travelers')).toBe(false)
    expect(nativeOperationsGuidance()).toContain(KEEP_SUBSCRIPTIONS_GUIDANCE)
    expect(nativeOperationsMetadata()).toMatchObject({ mode: 'off', subscriptions: 'keep' })
    const descriptor = (capabilityId: string) => ({ capabilityId, toolName: capabilityId.split('/')[1], displayName: '',
      description: 'flight subscribe booking', modelInputSchema: { type: 'object', properties: {} }, providerOutputSchema: {},
      backend: 'ANDROID_APPFUNCTIONS', availability: 'available', sideEffect: 'reversible', sensitivity: 'NONE',
      requiresUserPresence: false, providerPackage: 'com.dynamicworld.ticketbooking', raw: {} }) as any
    const found = searchSurfaceCatalog([descriptor(follow), descriptor(book)], { query: 'flight', limit: 10 }, () => true) as any
    expect(found.data.matches.map((m: any) => m.capability_id)).toEqual([follow])
    vi.stubEnv('OSA_NATIVE_SUBSCRIPTIONS', 'drop')
    expect(nativeOperationsMetadata()).not.toHaveProperty('subscriptions')
    expect(nativeOperationsGuidance()).not.toContain(KEEP_SUBSCRIPTIONS_GUIDANCE)
  })

  it('rejects a blocked OS device tool before Android dispatch', async () => {
    vi.stubEnv('OSA_NATIVE_OPERATIONS', 'off')
    const ctx = new Context()
    const request = vi.fn()
    ctx.provide('osSessions', { owns: () => true })
    ctx.provide('osAndroid', { request })
    const result = await new AndroidToolInvoker(ctx, {}).invoke('os.device_tools.call_device_tool.v1',
      { toolName: 'send_message', arguments: {} },
      { agent: { id: 'session-1' }, callId: 'call-1', signal: new AbortController().signal } as unknown as ToolRunContext)
    expect(result).toMatchObject({ status: 'denied', error: { code: 'APPFUNCTION_OUTSIDE_SURFACE' } })
    expect(request).not.toHaveBeenCalled()
  })

  it('hides the routing Skills from the model through the real registry and adds the guidance', async () => {
    const ctx = new Context()
    const registry = new SkillRegistry(ctx)
    ctx.provide('osSessions', { owns: () => true })
    const packaged = [...SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS, 'event-monitoring', 'task-management']
    registry.registerProvider(() => ({
      name: 'filesystem',
      list: async () => packaged.map(name => ({
        name, description: `packaged ${name}`, source: 'custom', provider: 'filesystem', rank: 300, locator: name,
        invocation: { modelInvocable: true, userInvocable: true },
      })),
      get: async (candidate: { name: string }) => ({
        name: candidate.name, description: `packaged ${candidate.name}`, source: 'custom', provider: 'filesystem',
        invocation: { modelInvocable: true, userInvocable: true }, content: 'body',
      }),
    }) as never)
    installNativeOperationsAblation(ctx, 'off')
    await new Promise(resolve => setTimeout(resolve, 0))
    const visible = (await registry.list()).filter(isModelInvocable).map(skill => skill.name).sort()
    expect(visible).toEqual(['event-monitoring', 'task-management'])

    let assembled: { contexts: { name: string; text: string }[] } | undefined
    await ctx.serial('system-prompt/assemble' as never, { contexts: [] } as never, { agent: {} } as never,
      (async () => ({ contexts: [] })) as never).then(value => { assembled = value as never })
    expect(assembled?.contexts).toEqual([{ name: 'osnative:native-operations', text: NO_NATIVE_OPERATIONS_GUIDANCE }])
  })

  it('on installs nothing', () => {
    const ctx = new Context()
    const register = vi.fn()
    ctx.provide('skills', { register })
    installNativeOperationsAblation(ctx, 'on')
    expect(register).not.toHaveBeenCalled()
  })
})
