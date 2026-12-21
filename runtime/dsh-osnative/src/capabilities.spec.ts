import { describe, expect, it } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import type { ToolDefinition, ToolRunContext } from '@deepseek-ai/dsh-tools'
import {
  CapabilityProjectionService,
  DEFAULT_CORE_TOOLS,
  isFirstClassAvailability,
  type ProjectionModeConfig,
} from './capabilities.js'
import { AppfnBridgeService, type AppfnBridgeConfig } from './appfn-bridge.js'
import { AndroidToolInvoker, brokerFailure } from './invoker.js'
import { PROTOCOL, type JsonObject, type WireFrame } from './wire.js'

describe('capability projection', () => {
  it('projects executable and user-authorizable capabilities', () => {
    expect(isFirstClassAvailability('available')).toBe(true)
    expect(isFirstClassAvailability('user_action_required')).toBe(true)
  })

  it('keeps blocked and unavailable descriptors out of the direct model surface', () => {
    expect(isFirstClassAvailability('blocked_build')).toBe(false)
    expect(isFirstClassAvailability('unavailable')).toBe(false)
  })
})

const APPFN_DESCRIPTOR = {
  capability_id: 'com.phoneuse.mgaode/osnative.maps.search_text.v1',
  tool_name: 'appfn_map_search_text',
  display_name: 'osnative.maps.search_text.v1',
  description: 'Search installed map data.',
  provider_kind: 'app_function',
  provider_package: 'com.phoneuse.mgaode',
  input_schema: { type: 'object', properties: {}, additionalProperties: false },
  output_schema: { type: 'object' },
  backend: 'ANDROID_APPFUNCTIONS',
  availability: 'blocked_build',
  unavailable_reason: 'AppFunctions is gated on this build',
  side_effect: 'none',
  sensitivity: 'NONE',
}

it.each(['paper-main', 'paper-main-plus-travelers'])(
  'projects only the configured AppFunctions in %s', async surface => {
  const previous = process.env.OSA_APPFUNCTION_SURFACE
  process.env.OSA_APPFUNCTION_SURFACE = surface
  try {
    const harness = createProjection({ enabled: true, serial: 'emulator-5554' }, { mode: 'full' })
    const allowed = { ...APPFN_DESCRIPTOR, capability_id: 'com.dynamicworld.ticketbooking/flight',
      tool_name: 'appfn_paper_flight', provider_package: 'com.dynamicworld.ticketbooking' }
    const travelers = { ...allowed, capability_id: 'com.dynamicworld.ticketbooking/listTravelerProfiles',
      tool_name: 'appfn_new_travelers' }
    const excluded = { ...allowed, capability_id: 'com.dynamicworld.hotelbooking/listHotelRooms',
      tool_name: 'appfn_new_rooms', provider_package: 'com.dynamicworld.hotelbooking' }
    await harness.snapshot([allowed, travelers, excluded, GUI_OBSERVE_DESCRIPTOR])
    const withTravelers = surface === 'paper-main-plus-travelers'
    expect(harness.service.list().map(d => d.capabilityId).sort()).toEqual([
      'com.dynamicworld.ticketbooking/flight',
      ...(withTravelers ? [travelers.capability_id] : []), 'gui.observe',
    ].sort())
    expect(harness.registered.has('appfn_paper_flight')).toBe(true)
    expect(harness.registered.has('appfn_new_travelers')).toBe(withTravelers)
    expect(harness.registered.has('appfn_new_rooms')).toBe(false)
    const found = harness.service.searchSurface({ query: 'traveler', limit: 10 })
    expect(JSON.stringify(found).includes(travelers.capability_id)).toBe(withTravelers)
  } finally {
    if (previous === undefined) delete process.env.OSA_APPFUNCTION_SURFACE
    else process.env.OSA_APPFUNCTION_SURFACE = previous
  }
})

const CALENDAR_APPFN_DESCRIPTOR = {
  ...APPFN_DESCRIPTOR,
  capability_id: 'com.dynamicworld.calendar/osnative.calendar.query_events.v1',
  tool_name: 'appfn_calendar_query_events',
  display_name: 'osnative.calendar.query_events.v1',
  description: 'Query Calendar events.',
  provider_package: 'com.dynamicworld.calendar',
}

const SYSTEM_DESCRIPTOR = {
  capability_id: 'osnative.system.get_battery.v1',
  tool_name: 'system_battery_get',
  display_name: 'Get battery',
  description: 'Read battery state.',
  input_schema: { type: 'object', properties: {}, additionalProperties: false },
  output_schema: { type: 'object' },
  backend: 'ANDROID_SYSTEM',
  availability: 'available',
  side_effect: 'none',
  sensitivity: 'NONE',
}

const LOCATION_DESCRIPTOR = {
  capability_id: 'system.location.get',
  tool_name: 'system_location_get',
  display_name: 'Get current location',
  description: 'Read a purpose-bound coarse or fine current location.',
  input_schema: {
    type: 'object',
    properties: {
      purpose: { type: 'string' },
      granularity: { type: 'string' },
      max_age_ms: { type: 'integer' },
    },
    required: ['purpose'],
    additionalProperties: false,
  },
  output_schema: { type: 'object' },
  backend: 'OS_NATIVE_SYSTEM_API',
  availability: 'available',
  side_effect: 'none',
  sensitivity: 'LOCATION',
}

const NOTE_SCHEMA_DESCRIPTOR = {
  capability_id: 'os.device_tools.get_note_tool_schema.v1',
  tool_name: 'get_note_tool_schema',
  display_name: 'get note tool schema',
  description: 'Get the exact OS Notes child-tool schemas.',
  input_schema: {
    type: 'object',
    properties: {},
    required: [],
    additionalProperties: false,
  },
  output_schema: { type: 'object' },
  backend: 'ADAPTER_POLICY',
  availability: 'available',
  side_effect: 'none',
  sensitivity: 'NONE',
}

const GUI_OBSERVE_DESCRIPTOR = {
  capability_id: 'gui.observe',
  tool_name: 'gui_observe',
  display_name: 'Observe GUI',
  description: 'Observe the current screen.',
  input_schema: { type: 'object', properties: {}, additionalProperties: false },
  output_schema: { type: 'object' },
  backend: 'ANDROID_GUI',
  availability: 'available',
  side_effect: 'none',
  sensitivity: 'NONE',
}

const GUI_CLICK_DESCRIPTOR = {
  capability_id: 'gui.tap',
  tool_name: 'gui_tap',
  display_name: 'Tap',
  description: 'Tap the screen.',
  input_schema: { type: 'object', properties: {}, additionalProperties: false },
  output_schema: { type: 'object' },
  backend: 'ANDROID_GUI',
  availability: 'available',
  side_effect: 'reversible',
  sensitivity: 'NONE',
}

const PROFILE_FILL_DESCRIPTOR = {
  capability_id: 'system.personal_profile.fill',
  tool_name: 'system_personal_profile_fill',
  display_name: 'Protected profile fill',
  description: 'Fill exact approved profile fields in the foreground App without returning values.',
  input_schema: {
    type: 'object',
    properties: {
      fields: { type: 'array', items: { type: 'string' } },
      purpose: { type: 'string' },
      destination_package: { type: 'string' },
      bindings: {
        type: 'array',
        items: {
          type: 'object',
          properties: {
            field_name: { type: 'string' },
            node_handle: { type: 'string' },
          },
          required: ['field_name', 'node_handle'],
          additionalProperties: false,
        },
      },
    },
    required: ['fields', 'purpose', 'destination_package', 'bindings'],
    additionalProperties: false,
  },
  output_schema: { type: 'object' },
  backend: 'OS_NATIVE_GUI',
  availability: 'available',
  side_effect: 'reversible',
  sensitivity: 'PERSONAL_PROFILE,SCREEN_CONTENT',
  requires_user_presence: true,
}

interface ProjectionHarness {
  readonly registered: Map<string, ToolDefinition>
  readonly service: CapabilityProjectionService
  readonly deviceRequests: JsonObject[]
  readonly deviceResults: JsonObject[]
  snapshot(capabilities: JsonObject[]): Promise<void>
}

function createProjection(bridgeConfig: AppfnBridgeConfig, projection?: ProjectionModeConfig): ProjectionHarness {
  const ctx = new Context()
  const handlers = new Map<string, (frame: WireFrame) => Promise<void>>()
  const registered = new Map<string, ToolDefinition>()
  const deviceRequests: JsonObject[] = []
  const deviceResults: JsonObject[] = []
  ctx.provide('osAndroid', {
    onFrame: (type: string, handler: (frame: WireFrame) => Promise<void>) => {
      handlers.set(type, handler)
      return () => handlers.delete(type)
    },
    send: async () => 'message-id',
    request: async (_type: string, body: JsonObject) => {
      deviceRequests.push(body)
      return { body: {
        session_id: body.session_id,
        call_id: body.call_id,
        result: deviceResults.shift() ?? brokerFailure('UNEXPECTED', 'unexpected device call', false),
      } }
    },
  })
  ctx.provide('tools', {
    get: (name: string) => registered.get(name),
    register: (definition: ToolDefinition) => {
      registered.set(definition.name, definition)
      return () => registered.delete(definition.name)
    },
  })
  ctx.provide('osSessions', { owns: () => true })
  new AndroidToolInvoker(ctx, {})
  new AppfnBridgeService(ctx, bridgeConfig)
  // Projection tests exercise explicit modes; production defaults to 'core'.
  const service = new CapabilityProjectionService(ctx, { projection: projection ?? { mode: 'full' } })
  return {
    registered,
    service,
    deviceRequests,
    deviceResults,
    snapshot: async (capabilities: JsonObject[]) => {
      await handlers.get('tools.snapshot')!({
        protocol: PROTOCOL,
        message_id: 'msg-1',
        connection_id: 'conn-1',
        seq: 1,
        type: 'tools.snapshot',
        body: { snapshot_id: 'snap-1', capabilities },
        auth: '',
      })
    },
  }
}

describe('capability projection with the AppFunctions ADB bridge', () => {
  it('reports unsupported schemas as unready, and recovers on a valid snapshot', async () => {
    const h = createProjection({ enabled: false })
    expect(h.service.status().ready).toBe(false)
    await h.snapshot([{ ...SYSTEM_DESCRIPTOR, input_schema: {
      type: 'object', properties: { entries: {
        type: 'array', minItems: 1, maxItems: 8, items: { type: 'string' },
      } }, additionalProperties: false,
    } }])
    expect(h.service.status().ready).toBe(false)
    expect(h.service.status().last_error).toContain('minItems')
    await h.snapshot([SYSTEM_DESCRIPTOR])
    expect(h.service.status()).toMatchObject({ ready: true, capability_count: 1, last_error: null })
  })
  it('does not project blocked_build AppFunctions while the bridge is disabled', async () => {
    const harness = createProjection({ enabled: false, serial: 'emulator-5554' })
    await harness.snapshot([APPFN_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    expect(harness.registered.has('appfn_map_search_text')).toBe(false)
    expect(harness.registered.has('system_battery_get')).toBe(true)
  })

  it('projects blocked_build AppFunctions with an honest bridge description when enabled', async () => {
    const harness = createProjection({ enabled: true, serial: 'emulator-5554' })
    await harness.snapshot([APPFN_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    const definition = harness.registered.get('appfn_map_search_text')
    expect(definition).toBeDefined()
    expect(definition!.description).toContain('Backend: ADB_SHELL_BRIDGE.')
    expect(definition!.description).not.toContain('Backend: ANDROID_APPFUNCTIONS')
    expect(definition!.description).toContain("Android's AppFunctionManagerService as the shell identity")
    expect(definition!.description).toContain('Current runtime path: available')
    expect(definition!.description).not.toContain('Current availability: blocked_build')
    expect(harness.registered.get('system_battery_get')!.description).toContain('Backend: ANDROID_SYSTEM.')
  })

  it('does not project blocked_build AppFunctions without a bridge service', async () => {
    const ctx = new Context()
    const handlers = new Map<string, (frame: WireFrame) => Promise<void>>()
    const registered = new Map<string, ToolDefinition>()
    ctx.provide('osAndroid', {
      onFrame: (type: string, handler: (frame: WireFrame) => Promise<void>) => {
        handlers.set(type, handler)
        return () => handlers.delete(type)
      },
      send: async () => 'message-id',
    })
    ctx.provide('tools', {
      register: (definition: ToolDefinition) => {
        registered.set(definition.name, definition)
        return () => registered.delete(definition.name)
      },
    })
    new CapabilityProjectionService(ctx, {})
    await handlers.get('tools.snapshot')!({
      protocol: PROTOCOL,
      message_id: 'msg-1',
      connection_id: 'conn-1',
      seq: 1,
      type: 'tools.snapshot',
      body: { snapshot_id: 'snap-1', capabilities: [APPFN_DESCRIPTOR] },
      auth: '',
    })
    expect(registered.has('appfn_map_search_text')).toBe(false)
  })

  it('keeps Calendar provider AppFunctions behind the OS facade in every projection mode', async () => {
    const full = createProjection({ enabled: true, serial: 'emulator-5554' }, { mode: 'full' })
    await full.snapshot([CALENDAR_APPFN_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    expect(full.registered.has('appfn_calendar_query_events')).toBe(false)
    expect(full.service.list().map(descriptor => descriptor.capabilityId))
      .toEqual(['osnative.system.get_battery.v1'])

    const core = createProjection({ enabled: true, serial: 'emulator-5554' }, { mode: 'core' })
    await core.snapshot([CALENDAR_APPFN_DESCRIPTOR])
    expect(core.registered.has('appfn_calendar_query_events')).toBe(false)
    expect(core.service.list()).toEqual([])
  })
})

describe('core projection mode', () => {
  it('preflight rejects missing, unavailable and unregistered GUI tools even with an accepted catalog', async () => {
    const h = createProjection({ enabled: false }, { mode: 'core' })
    const required = ['gui.observe', 'gui.screenshot', 'gui.click', 'gui.tap', 'gui.set.text',
      'gui.back', 'gui.scroll', 'system.apps.list', 'system.app.open']
    const descriptors = required.map(id => ({ ...GUI_OBSERVE_DESCRIPTOR,
      capability_id: id, tool_name: id.replaceAll('.', '_') }))
    await h.snapshot([SYSTEM_DESCRIPTOR])
    expect(h.service.status().ready).toBe(true)
    expect(h.service.status().gui_fallback.ready).toBe(false)
    expect(h.service.status().gui_fallback.missing_direct_capabilities).toEqual(required)
    await h.snapshot(descriptors.map(d => ({ ...d, availability: 'unavailable' })))
    expect(h.service.status().gui_fallback.ready).toBe(false)
    expect(h.service.status().gui_fallback.unavailable_capabilities).toEqual(required)
    await h.snapshot(descriptors)
    expect(h.service.status().gui_fallback.ready).toBe(true)
    h.registered.delete('gui_observe')
    expect(h.service.status().gui_fallback).toMatchObject({ ready: false,
      missing_direct_capabilities: ['gui.observe'], unavailable_capabilities: [] })
  })

  it.each(['core', 'full'] as const)('keeps all core GUI tools visible through accessibility loss and recovery in %s mode', async mode => {
    const h = createProjection({ enabled: false }, { mode })
    const gui = DEFAULT_CORE_TOOLS.filter(id => id.startsWith('gui.')).map(id => ({
      ...GUI_OBSERVE_DESCRIPTOR, capability_id: id, tool_name: id.replaceAll('.', '_'),
    }))
    for (const availability of ['unavailable', 'available', 'unavailable', 'available']) {
      await h.snapshot(gui.map(d => ({ ...d, availability,
        ...(availability === 'unavailable' ? { unavailable_reason: 'ACCESSIBILITY_NOT_ENABLED' } : {}),
      })))
      for (const descriptor of gui) {
        const tool = h.registered.get(descriptor.tool_name)
        expect(tool).toBeDefined()
        if (availability === 'unavailable') {
          expect(tool!.description).toContain('Last catalog availability: unavailable (ACCESSIBILITY_NOT_ENABLED)')
          expect(tool!.description).toContain('Android checks current state on invocation')
        } else {
          expect(tool!.description).not.toContain('ACCESSIBILITY_NOT_ENABLED')
        }
      }
    }
  })

  it('returns the live GUI error, then permits recovery without waiting for another catalog', async () => {
    const h = createProjection({ enabled: false }, { mode: 'core' })
    await h.snapshot([{ ...GUI_OBSERVE_DESCRIPTOR, availability: 'unavailable',
      unavailable_reason: 'ACCESSIBILITY_NOT_ENABLED' }])
    const failure = brokerFailure('ACCESSIBILITY_NOT_ENABLED', 'Accessibility is not connected', false, 'unavailable')
    const success: JsonObject = { status: 'success', data: { package: 'example.chat', nodes: [] } }
    h.deviceResults.push(failure, success)
    const tool = h.registered.get('gui_observe')!
    const exec = { agent: { id: 'session-1' }, callId: 'observe-1',
      signal: new AbortController().signal } as unknown as ToolRunContext
    expect(await tool.execute({}, exec)).toEqual(failure)
    expect(h.deviceRequests).toHaveLength(1)
    expect(await tool.execute({}, { ...exec, callId: 'observe-2' })).toEqual(success)
    expect(h.deviceRequests.map(r => r.capability_id)).toEqual(['gui.observe', 'gui.observe'])
  })

  it('does not expose blocked GUI builds, unavailable non-core tools or explicitly excluded GUI', async () => {
    const h = createProjection({ enabled: false }, { mode: 'full' })
    await h.snapshot([
      { ...GUI_OBSERVE_DESCRIPTOR, availability: 'blocked_build' },
      { ...SYSTEM_DESCRIPTOR, availability: 'unavailable' },
      { ...GUI_OBSERVE_DESCRIPTOR, capability_id: 'gui.find', tool_name: 'gui_find', availability: 'unavailable' },
    ])
    expect([...h.registered.keys()]).toEqual([])
    const custom = createProjection({ enabled: false }, { mode: 'core', coreTools: [] })
    await custom.snapshot([{ ...GUI_OBSERVE_DESCRIPTOR, availability: 'unavailable' }])
    expect(custom.registered.has('gui_observe')).toBe(false)
  })

  it('projects only default core tools and keeps the rest discoverable through the catalog', async () => {
    const harness = createProjection({ enabled: false }, { mode: 'core' })
    await harness.snapshot([
      GUI_OBSERVE_DESCRIPTOR,
      SYSTEM_DESCRIPTOR,
      LOCATION_DESCRIPTOR,
      NOTE_SCHEMA_DESCRIPTOR,
      GUI_CLICK_DESCRIPTOR,
    ])
    expect(DEFAULT_CORE_TOOLS).toContain('gui.observe')
    expect(DEFAULT_CORE_TOOLS).toContain('system.location.get')
    expect(DEFAULT_CORE_TOOLS).toContain('system.apps.list')
    expect(DEFAULT_CORE_TOOLS).toContain('system.app.get')
    expect(DEFAULT_CORE_TOOLS).toContain('system.image.load')
    expect(DEFAULT_CORE_TOOLS).toContain('os.device_tools.get_note_tool_schema.v1')
    expect(DEFAULT_CORE_TOOLS).toContain('os.device_tools.call_device_tool.v1')
    expect(harness.registered.has('gui_observe')).toBe(true)
    expect(harness.registered.has('system_location_get')).toBe(true)
    expect(harness.registered.has('get_note_tool_schema')).toBe(true)
    expect(harness.registered.has('system_battery_get')).toBe(false)
    expect(harness.registered.has('gui_tap')).toBe(true)
    expect(DEFAULT_CORE_TOOLS).toContain('system.personal_profile.list')
    // Non-core capabilities stay in the catalog, so os_search_tools can find
    // them and os_call can invoke them by capability_id.
    expect(harness.service.list().map(descriptor => descriptor.capabilityId))
      .toEqual([
        'os.device_tools.get_note_tool_schema.v1',
        'gui.observe',
        'gui.tap',
        'osnative.system.get_battery.v1',
        'system.location.get',
      ])
  })

  it('honors a configured coreTools list', async () => {
    const harness = createProjection({ enabled: false }, { mode: 'core', coreTools: ['osnative.system.get_battery.v1'] })
    await harness.snapshot([GUI_OBSERVE_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    expect(harness.registered.has('system_battery_get')).toBe(true)
    expect(harness.registered.has('gui_observe')).toBe(false)
  })

  it('still projects bridge-enabled blocked_build AppFunctions in core mode', async () => {
    const harness = createProjection({ enabled: true, serial: 'emulator-5554' }, { mode: 'core' })
    await harness.snapshot([APPFN_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    expect(harness.registered.has('appfn_map_search_text')).toBe(true)
    expect(harness.registered.has('system_battery_get')).toBe(false)
  })

  it('full mode projects every first-class-available capability', async () => {
    const harness = createProjection({ enabled: false }, { mode: 'full' })
    await harness.snapshot([GUI_OBSERVE_DESCRIPTOR, SYSTEM_DESCRIPTOR])
    expect(harness.registered.has('gui_observe')).toBe(true)
    expect(harness.registered.has('system_battery_get')).toBe(true)
  })

  it('accepts the protected profile schema but keeps it discovery-first in core mode', async () => {
    const core = createProjection({ enabled: false }, { mode: 'core' })
    await core.snapshot([PROFILE_FILL_DESCRIPTOR])
    expect(core.registered.has('system_personal_profile_fill')).toBe(false)
    expect(core.service.list()[0]).toMatchObject({
      capabilityId: 'system.personal_profile.fill',
      requiresUserPresence: true,
      sideEffect: 'reversible',
    })

    const full = createProjection({ enabled: false }, { mode: 'full' })
    await full.snapshot([PROFILE_FILL_DESCRIPTOR])
    const definition = full.registered.get('system_personal_profile_fill')
    expect(definition).toBeDefined()
    expect(definition!.description).toContain('Android may require the user')
  })
})

describe('read-only concurrency opt-in', () => {
  it('marks side_effect none tools concurrency-safe and side-effecting tools exclusive', async () => {
    const harness = createProjection({ enabled: false }, { mode: 'full' })
    await harness.snapshot([GUI_OBSERVE_DESCRIPTOR, GUI_CLICK_DESCRIPTOR])
    expect(harness.registered.get('gui_observe')!.isConcurrencySafe?.({})).toBe(true)
    expect(harness.registered.get('gui_tap')!.isConcurrencySafe?.({})).toBe(false)
  })
})
