import { Context } from '@deepseek-ai/cordis'
import type { ToolDefinition, ToolRunContext } from '@deepseek-ai/dsh-tools'
import { describe, expect, it, vi } from 'vitest'
import { AppfnBridgeService, ADB_SHELL_BRIDGE } from './appfn-bridge.js'
import type { CapabilityDescriptor } from './capabilities.js'
import { OsTools } from './tools.js'
import { Session, type SessionId } from '@deepseek-ai/dsh-session'
import { renderBrokerResult } from './invoker.js'

const EXCLUDED_APPFN: CapabilityDescriptor = {
  capabilityId: 'com.phoneuse.mgaode/osnative.maps.resolve_place.v1',
  toolName: 'app_mgaode_resolve_place_0813b38f',
  displayName: 'osnative.maps.resolve_place.v1',
  description: 'Resolve a place name.',
  modelInputSchema: {
    type: 'object',
    properties: { query: { type: 'string' } },
    required: ['query'],
    additionalProperties: false,
  },
  providerOutputSchema: {},
  backend: 'ANDROID_APPFUNCTIONS',
  availability: 'blocked_build',
  sideEffect: 'none',
  sensitivity: 'LOCATION',
  requiresUserPresence: false,
  providerPackage: 'com.phoneuse.mgaode',
  raw: {},
}

function fakeExec(): ToolRunContext {
  return {
    agent: { id: 'session-1' },
    callId: 'call-1',
    signal: new AbortController().signal,
  } as unknown as ToolRunContext
}

describe('historical image recall tool', () => {
  it('does not load historical attachments in text mode', async () => {
    vi.stubEnv('OSA_OBSERVATION_MODE', 'text')
    vi.stubEnv('OSA_MODEL_INPUT', 'text')
    try {
      const ctx = new Context()
      const registered = new Map<string, ToolDefinition>()
      const recall = vi.fn()
      ctx.provide('tools', { register: (tool: ToolDefinition) => { registered.set(tool.name, tool); return () => {} } })
      ctx.provide('osCapabilities', { list: () => [] })
      ctx.provide('osSessions', { owns: () => true })
      ctx.provide('osImageRetention', { recall })
      new OsTools(ctx, {})
      const result = await registered.get('os_recall_images')!.execute({ attachment_ids: ['old-image'] }, fakeExec())
      expect(result).toMatchObject({ status: 'unavailable', error: { code: 'IMAGE_INPUT_DISABLED' } })
      expect(recall).not.toHaveBeenCalled()
      expect(renderBrokerResult(result).every(block => block.type === 'text')).toBe(true)
    } finally {
      vi.unstubAllEnvs()
    }
  })
  it('checks Session ownership and identifiers, then renders the original attachment', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const session = Session.create('session-1' as SessionId)
    const attachment = { attachmentId: 'att-before', mediaType: 'image/jpeg', bytes: 1024, width: 100, height: 100 }
    const recall = vi.fn(() => [attachment])
    const owns = vi.fn(() => true)
    ctx.provide('tools', { register: (tool: ToolDefinition) => { registered.set(tool.name, tool); return () => {} } })
    ctx.provide('osCapabilities', { list: () => [] })
    ctx.provide('osSessions', { owns })
    ctx.provide('osImageRetention', { recall })
    new OsTools(ctx, {})
    const tool = registered.get('os_recall_images')!
    const exec = { ...fakeExec(), agent: { id: 'session-1', session } } as unknown as ToolRunContext
    await expect(tool.execute({ attachment_ids: [42] }, exec)).rejects.toThrow('must be a string')
    for (const ids of [[], ['x', 'x'], ['a', 'b', 'c', 'd', 'e'], ['x'.repeat(257)]]) {
      expect(await tool.execute({ attachment_ids: ids }, exec)).toMatchObject({ error: { code: 'INVALID_ARGUMENTS' } })
    }
    expect(recall).not.toHaveBeenCalled()
    owns.mockReturnValueOnce(false)
    expect(await tool.execute({ attachment_ids: ['att-before'] }, exec)).toMatchObject({ error: { code: 'NO_ANDROID_SESSION' } })
    const result = await tool.execute({ attachment_ids: ['att-before'] }, exec)
    expect(recall).toHaveBeenCalledWith(session, ['att-before'])
    expect(result).toMatchObject({ data: { historical: true } })
    expect(renderBrokerResult(result)).toContainEqual({ type: 'image', attachment })
  })
})

describe('os_call AppFunctions routing', () => {
  it('does not advertise or route AppFunctions when the catalog was rejected', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const invoke = vi.fn()
    ctx.provide('tools', { register: (definition: ToolDefinition) => {
      registered.set(definition.name, definition)
      return () => registered.delete(definition.name)
    } })
    ctx.provide('osInvoker', { invoke })
    ctx.provide('osCapabilities', { list: () => [], status: () => ({ ready: false }) })
    new OsTools(ctx, {})
    for (const [name, args] of [
      ['os_search_tools', { query: 'flight' }],
      ['os_call', { capability_id: EXCLUDED_APPFN.capabilityId, arguments: {} }],
    ] as const) {
      const result = await registered.get(name)!.execute(args, fakeExec())
      expect(result).toMatchObject({ error: { code: 'CAPABILITY_CATALOG_NOT_READY' } })
    }
    expect(invoke).not.toHaveBeenCalled()
  })
  it('uses the bridge for a searchable capability excluded only from first-class projection', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const invoke = vi.fn(async () => ({ status: 'blocked', backend: 'ANDROID_APPFUNCTIONS' }))
    ctx.provide('tools', {
      register: (definition: ToolDefinition) => {
        registered.set(definition.name, definition)
        return () => registered.delete(definition.name)
      },
    })
    ctx.provide('osInvoker', { invoke })
    ctx.provide('osCapabilities', { list: () => [EXCLUDED_APPFN], status: () => ({ ready: true }) })
    ctx.provide('osSessions', { owns: () => true })

    const bridge = new AppfnBridgeService(ctx, {
      enabled: true,
      serial: 'emulator-5554',
      excludeCapabilityIds: [EXCLUDED_APPFN.capabilityId],
    })
    const execute = vi.spyOn(bridge, 'execute').mockResolvedValue({
      status: 'success',
      backend: ADB_SHELL_BRIDGE,
      data: { places: [{ name: '三里屯' }] },
    })
    new OsTools(ctx, {})

    expect(bridge.shouldProject(EXCLUDED_APPFN)).toBe(false)
    expect(bridge.canExecute(EXCLUDED_APPFN)).toBe(true)
    const result = await registered.get('os_call')!.execute({
      capability_id: EXCLUDED_APPFN.capabilityId,
      arguments: { query: '三里屯' },
    }, fakeExec())

    expect(execute).toHaveBeenCalledWith(EXCLUDED_APPFN, { query: '三里屯' }, expect.any(Object))
    expect(invoke).not.toHaveBeenCalled()
    expect(result).toMatchObject({ status: 'success', backend: ADB_SHELL_BRIDGE })
  })
})

describe('notify_user continuation', () => {
  it('publishes only the actual invoker receipt and preserves an unconfirmed Android submission', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const receipt = { protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification',
      submitted: true, submitted_at_ms: 100, observed: false }
    const returned = { status: 'unavailable', data: { delivery: receipt },
      error: { code: 'NOTIFICATION_DELIVERY_UNCONFIRMED' } }
    const recordClientDelivery = vi.fn()
    ctx.provide('tools', { register: (tool: ToolDefinition) => { registered.set(tool.name, tool); return () => registered.delete(tool.name) } })
    ctx.provide('osInvoker', { invoke: vi.fn(async () => returned) })
    ctx.provide('osCapabilities', { list: () => [] })
    ctx.provide('osSessions', { owns: () => true, recordClientDelivery, clientDeliveryStreamId: () => 'delivery-test-stream' })
    new OsTools(ctx, {})
    expect(await registered.get('notify_user')!.execute({ message: 'The model says delivered' }, fakeExec())).toEqual(returned)
    expect(recordClientDelivery).toHaveBeenCalledExactlyOnceWith('session-1', 'call-1', returned, 'delivery-test-stream')
    expect(receipt).not.toHaveProperty('text')
  })

  it('returns the delivery result without closing a turn that may have further work', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const invoke = vi
      .fn()
      .mockResolvedValueOnce({ status: 'success', notification_id: 17 })
      .mockResolvedValueOnce({ status: 'failed', error: 'not_posted' })
    ctx.provide('tools', {
      register: (definition: ToolDefinition) => {
        registered.set(definition.name, definition)
        return () => registered.delete(definition.name)
      },
    })
    ctx.provide('osInvoker', { invoke })
    ctx.provide('osCapabilities', { list: () => [] })
    ctx.provide('osSessions', { owns: () => true })
    new OsTools(ctx, {})

    const successConclusion = vi.fn()
    const successExec = {
      ...fakeExec(),
      concludeTurn: successConclusion,
    } as unknown as ToolRunContext
    const failedConclusion = vi.fn()
    const failedExec = {
      ...fakeExec(),
      concludeTurn: failedConclusion,
    } as unknown as ToolRunContext
    const tool = registered.get('notify_user')!

    const success = await tool.execute({ message: '航班已取消。' }, successExec)
    const failure = await tool.execute({ message: '航班已取消。' }, failedExec)

    expect(success).toMatchObject({ status: 'success', notification_id: 17 })
    expect(failure).toMatchObject({ status: 'failed', error: 'not_posted' })
    expect(successConclusion).not.toHaveBeenCalled()
    expect(failedConclusion).not.toHaveBeenCalled()
  })
})

describe('monitor registration contract', () => {
  it('exposes coarse package-change watches without requiring private App fields', () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    ctx.provide('tools', {
      register: (definition: ToolDefinition) => {
        registered.set(definition.name, definition)
        return () => registered.delete(definition.name)
      },
    })
    ctx.provide('osInvoker', { invoke: vi.fn() })
    ctx.provide('osCapabilities', { list: () => [] })
    ctx.provide('osSessions', { owns: () => true })
    new OsTools(ctx, {})

    const monitor = registered.get('os_monitor_register')!
    const parameters = monitor.parameters as unknown as {
      properties: Record<string, unknown>
    }
    const eventType = parameters.properties.event_type as { description?: string }
    const filter = parameters.properties.filter as {
      description?: string
      properties: {
        text_pattern: { type: string; description: string }
        direction: { enum: string[] }
        threshold_percent: { type: string; description: string }
      }
    }
    const expiry = parameters.properties.expires_at as { oneOf?: Array<{ type?: string }> }

    expect(eventType.description).toContain('{"source":"notification","event_type":"changed"}')
    expect(eventType.description).toContain('without a source prefix')
    expect(eventType.description).toContain('Registration success does not prove')
    expect(eventType.description).toContain('callback source is documented or observed')
    expect(filter.description.toLowerCase()).toContain('prefer {}')
    expect(filter.properties.direction.enum).toEqual(['above', 'below'])
    expect(filter.properties.threshold_percent.type).toBe('integer')
    expect(filter.properties.threshold_percent.description).toContain('0 to 100')
    expect(filter.properties.text_pattern.type).toBe('string')
    expect(filter.properties.text_pattern.description).toContain('literal substring')
    expect(filter.properties.text_pattern.description).toContain('not a regular expression')
    expect(filter.properties.text_pattern.description).toContain('title and text')
    expect(expiry.oneOf?.map(item => item.type)).toEqual(['integer', 'string', 'null'])
  })
})


describe('task monitor cleanup identity', () => {
  it('removes every orphan independently under a call-id-caching Android broker', async () => {
    const ctx = new Context()
    const registered = new Map<string, ToolDefinition>()
    const remaining = new Set(['mon-a', 'mon-b', 'mon-c'])
    const cache = new Map<string, unknown>()
    const invoke = vi.fn(async (_id: string, args: { monitor_id: string }, exec: ToolRunContext) => {
      const key = String(exec.callId)
      if (cache.has(key)) return cache.get(key)
      const result = { status: 'success', data: { monitor_id: args.monitor_id, removed: remaining.delete(args.monitor_id) } }
      cache.set(key, result)
      return result
    })
    const forget = vi.fn()
    ctx.provide('tools', { register: (tool: ToolDefinition) => { registered.set(tool.name, tool); return () => {} } })
    ctx.provide('osCapabilities', { list: () => [] })
    ctx.provide('osSessions', { owns: () => true })
    ctx.provide('osInvoker', { invoke, removeTaskMonitor: async (_task: string, monitorId: string, exec: ToolRunContext) => {
      const result = await invoke('os.monitor.remove', { monitor_id: monitorId }, exec)
      forget('original-session', monitorId)
      return result
    } })
    ctx.provide('osTasks', {
      execute: () => ({ status: 'success', data: { status: 'completed' } }),
      activation: { closedTaskMonitors: () => ['mon-a', 'mon-b', 'mon-c'].map(monitor_id => ({ monitor_id, session_id: 'original-session' })), forget },
    })
    const exec = fakeExec()
    new OsTools(ctx, {})
    const result = await registered.get('os_task_update')!.execute({ task_id: 'task_' + 'a'.repeat(32), expected_revision: 1, status: 'completed' }, exec)
    expect(result).toMatchObject({ status: 'success', monitor_cleanup: [
      { data: { monitor_id: 'mon-a', removed: true } },
      { data: { monitor_id: 'mon-b', removed: true } },
      { data: { monitor_id: 'mon-c', removed: true } },
    ] })
    expect(remaining.size).toBe(0)
    expect(forget.mock.calls).toEqual([['original-session', 'mon-a'], ['original-session', 'mon-b'], ['original-session', 'mon-c']])
    // Retrying the same parent call reuses each child identity, not another monitor's receipt.
    await registered.get('os_task_update')!.execute({ task_id: 'task_' + 'a'.repeat(32), expected_revision: 1, status: 'completed' }, exec)
    expect(cache.size).toBe(3)
  })
})
