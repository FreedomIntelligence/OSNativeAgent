import { fileURLToPath } from 'node:url'
import { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import type { ToolDefinition, ToolExecution } from '@deepseek-ai/dsh-tools'
import { describe, expect, it, vi } from 'vitest'
import type { CapabilityDescriptor } from './capabilities.js'
import { AppfnToolDisclosureService, skillTextInContext, successfulLoadedSkills } from './tool-disclosure.js'
import { MONITOR_TOOL_CONTRACT } from './runtime-tool-contract.js'
import { OsTools } from './tools.js'

const skillRoot = fileURLToPath(new URL('../skills/', import.meta.url))

const flight = descriptor(
  'app_ticketbooking_flight_265ce2f2',
  'com.dynamicworld.ticketbooking/flight',
)
const map = descriptor(
  'app_mgaode_maps_textsearch_48eec731',
  'com.phoneuse.mgaode/maps_textsearch',
)
const notes = descriptor(
  'app_notes_search_cace38c6',
  'org.osnative.notes/osnative.notes.search.v1',
)

describe('AppfnToolDisclosureService', () => {
  it.each(['all', 'skill', 'broker'] as const)('adds live method-to-tool mappings to a successful Skill load in %s mode', async mode => {
    const traveler = descriptor('app_ticketbooking_listtravelerprofiles_livehash', 'com.dynamicworld.ticketbooking/listTravelerProfiles')
    const h = createHarness(mode, [flight, traveler, map])
    const original = { type: 'text' as const, text: '<skill_content>Call listTravelerProfiles().</skill_content>' }
    const result = await h.ctx.waterfall(h.ctx as never, 'tools/post-execute', {
      name: 'skill', arguments: { name: 'flight-travel' }, agent: h.agent, callId: 'load',
    } as unknown as ToolExecution, { isError: false, value: null, content: [original] },
    () => Promise.resolve({ kind: 'accept' as const }))
    expect(result).toMatchObject({ kind: 'accept', content: [original, { type: 'text', text: expect.stringContaining('com.dynamicworld.ticketbooking/listTravelerProfiles ->') }] })
    const text = JSON.stringify(result)
    expect(text).not.toContain(map.toolName)
    expect(text).not.toContain('50b1a28c') // No baked-in hash from an experiment.
    expect(text).toContain(mode === 'broker' ? 'os_call with capability_id=' : traveler.toolName)
    if (mode === 'broker') expect(text).not.toContain(traveler.toolName)
  })

  it('adds mappings for explicit Skill invocation and respects excluded interfaces', async () => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', 'paper-main')
    try {
      const traveler = descriptor('app_traveler_hidden', 'com.dynamicworld.ticketbooking/listTravelerProfiles')
      const h = createHarness('skill', [flight, traveler])
      const result = await h.ctx.waterfall(h.ctx as never, 'agent/pre-step', { agent: h.agent, messages: [], turn: 1, step: 1,
        signal: new AbortController().signal }, () => Promise.resolve({ kind: 'enter' as const, messages: [{
        content: [{ type: 'text' as const, text: '<skill_content />' }], source: { kind: 'skill-invocation', name: 'flight-travel' },
      }] }))
      expect(JSON.stringify(result)).toContain(flight.toolName)
      expect(JSON.stringify(result)).not.toContain(traveler.toolName)
      expect(JSON.stringify(result)).not.toContain('listTravelerProfiles ->')
    } finally { vi.unstubAllEnvs() }
  })
  it.each(['all', 'skill', 'broker'] as const)('checks core monitor tools in %s mode without adding AppFunctions', async mode => {
    const harness = createHarness(mode, [flight, map])
    await harness.service.prepare(harness.agent)
    const before = harness.service.inspect(harness.agent)
    await harness.service.revealSkill(harness.agent, 'event-monitoring')
    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['event-monitoring'],
      runtimeToolNames: MONITOR_TOOL_CONTRACT.tools.map(tool => tool.name).sort(),
      visibleToolNames: before.visibleToolNames,
      hiddenToolNames: before.hiddenToolNames,
    })
    expect(harness.denials.flat()).not.toContain('os_monitor_register')
  })

  it.each(['absent', 'mismatched'] as const)('returns a Skill error when a required core tool is %s', async fault => {
    const harness = createHarness('skill', [flight])
    if (fault === 'absent') harness.tools.delete('os_monitor_register')
    else harness.tools.set('os_monitor_register', {
      ...harness.tools.get('os_monitor_register')!, parameters: { type: 'object', properties: {} },
    })
    const decision = await harness.ctx.waterfall(harness.ctx as never, 'tools/post-execute', {
      name: 'skill', arguments: { name: 'event-monitoring' }, agent: harness.agent,
    } as unknown as ToolExecution, { isError: false, value: null, content: [] },
    () => Promise.resolve({ kind: 'accept' as const }))
    expect(decision).toMatchObject({ kind: 'block', feedback: [{ type: 'text', text: expect.stringContaining('os_monitor_register') }] })
    expect(harness.service.inspect(harness.agent).loadedSkills).toEqual([])
  })

  it('revalidates restored core contracts and does not bypass a failed restoration on retry', async () => {
    const harness = createHarness('all', [], [
      skillCall('monitor', 'event-monitoring'), skillResult('monitor', false),
    ] as SessionEvent[])
    const register = harness.tools.get('os_monitor_register')!
    harness.tools.delete('os_monitor_register')
    await expect(harness.service.prepare(harness.agent)).rejects.toThrow('unavailable')
    await expect(harness.service.prepare(harness.agent)).rejects.toThrow('unavailable')
    harness.tools.set('os_monitor_register', register)
    await harness.service.prepare(harness.agent)
    expect(harness.service.inspect(harness.agent).loadedSkills).toEqual(['event-monitoring'])
  })

  it('rejects an explicit Skill invocation with missing core tools before the model step', async () => {
    const harness = createHarness('skill', [])
    harness.tools.delete('os_monitor_list')
    await expect(harness.ctx.waterfall(harness.ctx as never, 'agent/pre-step', {
      agent: harness.agent, messages: [], turn: 1, step: 1,
      signal: new AbortController().signal,
    }, () => Promise.resolve({ kind: 'enter' as const, messages: [{
      content: [{ type: 'text' as const, text: '<skill_content />' }],
      source: { kind: 'skill-invocation', name: 'event-monitoring' },
    }] }))).rejects.toThrow('os_monitor_list')
  })

  it('starts with bridge AppFunctions hidden, then reveals only the loaded Skill contract', async () => {
    const harness = createHarness('skill', [flight, map, notes])

    await harness.service.prepare(harness.agent)
    expect(harness.denials).toEqual([[
      flight.toolName,
      map.toolName,
      notes.toolName,
    ].sort()])

    await harness.service.revealSkill(harness.agent, 'flight-travel')

    expect(harness.denials.at(-1)).toEqual([map.toolName, notes.toolName].sort())
    expect(harness.service.inspect(harness.agent)).toMatchObject({
      mode: 'skill',
      loadedSkills: ['flight-travel'],
      visibleToolNames: [flight.toolName],
      hiddenToolNames: [map.toolName, notes.toolName].sort(),
    })
    expect(harness.disposals[0]).toHaveBeenCalledOnce()
  })

  it('reveals home and health independently and keeps unrelated tools hidden', async () => {
    const home = descriptor('app_home_details', 'com.dynamicworld.smarthome/get_device_details')
    const health = descriptor('app_health_heart', 'com.dynamicworld.healthmanager/get_heart_rate')
    const harness = createHarness('skill', [home, health, flight])
    await harness.service.prepare(harness.agent)
    expect(harness.service.inspect(harness.agent).visibleToolNames).toEqual([])
    await harness.service.revealSkill(harness.agent, 'smart-home')
    expect(harness.service.inspect(harness.agent).visibleToolNames).toEqual([home.toolName])
    await harness.service.revealSkill(harness.agent, 'health-manager')
    expect(harness.service.inspect(harness.agent)).toMatchObject({
      visibleToolNames: [home.toolName, health.toolName].sort(),
      hiddenToolNames: [flight.toolName],
    })
  })

  it('unions overlapping Skill contracts without revealing an uncovered capability', async () => {
    const harness = createHarness('skill', [flight, map, notes])
    await harness.service.prepare(harness.agent)

    await harness.service.revealSkill(harness.agent, 'flight-travel')
    await harness.service.revealSkill(harness.agent, 'map-navigation')

    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['flight-travel', 'map-navigation'],
      visibleToolNames: [flight.toolName, map.toolName].sort(),
      hiddenToolNames: [notes.toolName],
    })
  })

  it('restores only successful Skill loads from durable Session events', async () => {
    const events = [
      skillCall('call-flight', 'flight-travel'),
      skillResult('call-flight', false),
      skillCall('call-map', 'map-navigation'),
      skillResult('call-map', true),
    ] as unknown as SessionEvent[]
    const harness = createHarness('skill', [flight, map, notes], events)

    await harness.service.prepare(harness.agent)

    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['flight-travel'],
      visibleToolNames: [flight.toolName],
      hiddenToolNames: [map.toolName, notes.toolName].sort(),
    })
  })

  it('does not reinterpret the OS broker contract as an AppFunction disclosure contract', async () => {
    const harness = createHarness('skill', [flight, map, notes])
    await harness.service.prepare(harness.agent)

    await harness.service.revealSkill(harness.agent, 'os-system-tools')

    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['os-system-tools'],
      // Stable OS getters/dispatcher are core tools outside this
      // AppFunction-only visibility snapshot.
      visibleToolNames: [],
      hiddenToolNames: [flight.toolName, map.toolName, notes.toolName].sort(),
    })
    expect(harness.denials.flat()).not.toContain('os_search_tools')
    expect(harness.denials.flat()).not.toContain('os_call')
  })

  it('rejects a path-traversing contract declaration without revealing tools', async () => {
    const harness = createHarness('skill', [flight, map])
    await harness.service.prepare(harness.agent)

    await harness.service.revealSkill(harness.agent, 'unsafe-contract')

    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['unsafe-contract'],
      visibleToolNames: [],
      hiddenToolNames: [flight.toolName, map.toolName].sort(),
    })
  })

  it('supports legacy all and strict broker modes as explicit ablations', async () => {
    const broad = createHarness('all', [flight, map])
    await broad.service.prepare(broad.agent)
    expect(broad.denials).toEqual([])
    expect(broad.service.inspect(broad.agent).visibleToolNames).toEqual([flight.toolName, map.toolName].sort())

    const broker = createHarness('broker', [flight, map])
    await broker.service.prepare(broker.agent)
    await broker.service.revealSkill(broker.agent, 'flight-travel')
    expect(broker.service.inspect(broker.agent)).toMatchObject({
      visibleToolNames: [],
      hiddenToolNames: [flight.toolName, map.toolName].sort(),
    })
  })

  it('reveals a user-explicit Skill from the composed pre-step messages', async () => {
    const harness = createHarness('skill', [flight, map, notes])
    harness.ctx.on('agent/pre-step', async (_payload, next) => {
      const decision = await next()
      if (decision.kind === 'reject') return decision
      return {
        ...decision,
        messages: [
          ...decision.messages,
          {
            content: [{ type: 'text', text: '<skill_content />' }],
            source: { kind: 'skill-invocation', name: 'map-navigation', form: 'instructions' },
          },
        ],
      }
    })

    await harness.ctx.waterfall(harness.ctx as never, 'agent/pre-step', {
      agent: harness.agent,
      messages: [],
      turn: 1,
      step: 1,
      signal: new AbortController().signal,
    }, () => Promise.resolve({ kind: 'enter' as const, messages: [] }))

    expect(harness.service.inspect(harness.agent)).toMatchObject({
      loadedSkills: ['map-navigation'],
      visibleToolNames: [map.toolName],
      hiddenToolNames: [flight.toolName, notes.toolName].sort(),
    })
  })
})

describe('successfulLoadedSkills', () => {
  it('deduplicates successful calls and ignores malformed arguments and failed results', () => {
    const events = [
      skillCall('a', 'flight-travel'),
      skillResult('a', false),
      skillCall('b', 'flight-travel'),
      skillResult('b', false),
      { type: 'tool/call', data: { callId: 'c', name: 'skill', arguments: '{' } },
      skillResult('c', false),
      skillCall('d', 'map-navigation'),
      skillResult('d', true),
      {
        type: 'user/message',
        data: { source: { kind: 'skill-invocation', name: 'ride-hailing' } },
      },
    ] as unknown as SessionEvent[]

    expect(successfulLoadedSkills(events)).toEqual(['flight-travel', 'ride-hailing'])
  })
})

function createHarness(
  mode: 'all' | 'skill' | 'broker',
  projected: CapabilityDescriptor[],
  events: readonly SessionEvent[] = [],
): {
  readonly ctx: Context
  readonly service: AppfnToolDisclosureService
  readonly agent: Agent
  readonly tools: Map<string, ToolDefinition>
  readonly denials: string[][]
  readonly disposals: ReturnType<typeof vi.fn>[]
} {
  const ctx = new Context()
  const denials: string[][] = []
  const disposals: ReturnType<typeof vi.fn>[] = []
  const tools = new Map<string, ToolDefinition>()
  ctx.provide('tools', {
    register: (tool: ToolDefinition) => { tools.set(tool.name, tool); return () => tools.delete(tool.name) },
    get: (name: string) => tools.get(name),
  })
  new OsTools(ctx, {})
  for (const d of projected) tools.set(d.toolName, { name: d.toolName } as ToolDefinition)
  const agentCtx = {
    tools: {
      restrict: ({ deny }: { deny?: readonly string[] }) => {
        denials.push([...(deny ?? [])])
        const dispose = vi.fn()
        disposals.push(dispose)
        return dispose
      },
    },
  } as unknown as Context
  const agent = {
    id: 'osa_disclosure-test',
    ctx: agentCtx,
    session: {
      events,
      header: { cwd: '/tmp' },
      surface: { nodes: [] },
    },
  } as unknown as Agent
  ctx.provide('agents', { get: () => agent })
  ctx.provide('osSessions', { owns: (candidate: Agent) => candidate === agent })
  ctx.provide('osCapabilities', { projectedAppFunctions: () => projected, list: () => projected })
  ctx.provide('skills', {
    get: async (name: string) => ({
      name,
      path: `${skillRoot}${name}/SKILL.md`,
      metadata: name === 'event-monitoring'
        ? { osnative: { 'runtime-tool-contract': 'tool-contract.json' } }
        : name === 'os-system-tools'
        ? undefined
        : name === 'unsafe-contract'
          ? { osnative: { 'appfunction-contract': '../tool-contract.json' } }
          : { osnative: { 'appfunction-contract': 'tool-contract.json' } },
    }),
  })
  return {
    ctx,
    service: new AppfnToolDisclosureService(ctx, { mode }),
    agent,
    tools,
    denials,
    disposals,
  }
}

function descriptor(toolName: string, capabilityId: string): CapabilityDescriptor {
  return { toolName, capabilityId } as CapabilityDescriptor
}

function skillCall(callId: string, name: string): unknown {
  return {
    type: 'tool/call',
    data: { callId, name: 'skill', arguments: JSON.stringify({ name }) },
  }
}

function skillResult(toolCallId: string, isError: boolean): unknown {
  return {
    type: 'tool/result',
    data: {
      message: {
        content: [{ type: 'tool-result', toolCallId, isError, content: [] }],
      },
    },
  }
}

describe('repeated Skill loads', () => {
  const call = (seq: number, callId: string, name: string) => ({ seq, type: 'tool/call', data: { name: 'skill', callId, arguments: JSON.stringify({ name }) } })
  const result = (seq: number, callId: string, text: string, isError = false) => ({ seq, type: 'tool/result', data: { message: { content: [
    { type: 'tool-result', toolCallId: callId, isError, content: [{ type: 'text', text }] }] } } })
  const events = [call(0, 'a', 'flight-travel'), result(1, 'a', '<skill_content name="flight-travel">rules</skill_content>'),
    call(2, 'b', 'event-monitoring'), result(3, 'b', 'failed', true)] as unknown as SessionEvent[]

  it('recognizes a full Skill body still on the model surface', () => {
    expect(skillTextInContext(events, [0, 1, 2, 3], 'flight-travel', 'new')).toBe(true)
  })

  it('sends the Skill again when its body left the surface, failed, or is the current call', () => {
    expect(skillTextInContext(events, [0, 2, 3], 'flight-travel', 'new')).toBe(false)
    expect(skillTextInContext(events, [0, 1, 2, 3], 'event-monitoring', 'new')).toBe(false)
    expect(skillTextInContext(events, [0, 1], 'flight-travel', 'a')).toBe(false)
  })
})
