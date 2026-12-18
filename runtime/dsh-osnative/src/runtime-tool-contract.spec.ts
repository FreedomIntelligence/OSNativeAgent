import { readFileSync } from 'node:fs'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime, validateJsonSchemaValue, type ToolExecutionInput } from '@deepseek-ai/dsh-tools'
import { describe, expect, it, vi } from 'vitest'
import { OsTools } from './tools.js'
import {
  MONITOR_TOOL_CONTRACT,
  assertRuntimeToolsAvailable,
  parseRuntimeToolContract,
  RuntimeToolContractError,
} from './runtime-tool-contract.js'

function createRuntime() {
  const ctx = new Context()
  ctx.provide('systemPrompt', { tools: vi.fn() })
  ctx.provide('osSessions', { owns: (agent: { id?: string } | undefined) => agent?.id === 'osa_contract-test' })
  new ToolRuntime(ctx)
  const invoke = vi.fn(async () => ({ status: 'success', data: { monitor_id: 'mon-1' }, backend: 'ANDROID_OS' }))
  ctx.provide('osInvoker', { invoke })
  ctx.provide('osCapabilities', { list: () => [] })
  new OsTools(ctx, {})
  return { ctx, invoke }
}

function call(name: string, args: unknown): ToolExecutionInput {
  return {
    callId: 'call-monitor',
    agent: { id: 'osa_contract-test' },
    name,
    arguments: args,
    signal: new AbortController().signal,
  } as unknown as ToolExecutionInput
}

describe('runtime Skill tool contract', () => {
  it('rejects malformed contracts, duplicate tools and unsupported schemas', () => {
    expect(() => parseRuntimeToolContract({ tools: [] })).toThrow(RuntimeToolContractError)
    const duplicate = structuredClone(MONITOR_TOOL_CONTRACT)
    expect(() => parseRuntimeToolContract({ ...duplicate, tools: [...duplicate.tools, duplicate.tools[0]] }))
      .toThrow('duplicate')
    const invalid = structuredClone(MONITOR_TOOL_CONTRACT)
    invalid.tools[0]!.parameters.type = 'array' as never
    expect(() => parseRuntimeToolContract(invalid)).toThrow(RuntimeToolContractError)
  })

  it('supplies real model-facing schemas and callable core tools before any Skill load', async () => {
    const { ctx, invoke } = createRuntime()
    expect(() => assertRuntimeToolsAvailable(MONITOR_TOOL_CONTRACT, name => ctx.tools.get(name))).not.toThrow()
    const schemas = ctx.tools.schemas()
    for (const declared of MONITOR_TOOL_CONTRACT.tools) {
      expect(schemas.find(tool => tool.name === declared.name)).toEqual({
        name: declared.name,
        description: declared.description,
        parameters: declared.parameters,
      })
    }
    const cases = [
      ['os_monitor_register', 'os.monitor.register', { source: 'notification', event_type: 'changed', package_name: 'com.dynamicworld.sms', filter: {}, one_shot: false }],
      ['os_monitor_list', 'os.monitor.list', {}],
      ['os_monitor_remove', 'os.monitor.remove', { monitor_id: 'mon-1' }],
    ] as const
    for (const [name, capabilityId, args] of cases) {
      const result = await ctx.tools.execute(call(name, args))
      expect(result).toMatchObject({ isError: false, value: { status: 'success', data: { monitor_id: 'mon-1' } } })
      expect(invoke).toHaveBeenLastCalledWith(capabilityId, args, expect.objectContaining({ name }))
      expect(ctx.tools.executionMode(call(name, args)).kind).toBe(name === 'os_monitor_list' ? 'parallel' : 'exclusive')
    }
  })

  it('rejects invalid arguments and caller-supplied Session bindings before dispatch', async () => {
    const { ctx, invoke } = createRuntime()
    for (const [name, args] of [
      ['os_monitor_register', { source: 'calendar', event_type: 'changed' }],
      ['os_monitor_register', { source: 'notification' }],
      ['os_monitor_register', { source: 'notification', event_type: 'changed', session_id: 'another-session' }],
      ['os_monitor_list', { session_id: 'another-session' }],
      ['os_monitor_remove', {}],
    ] as const) {
      expect(await ctx.tools.execute(call(name, args))).toMatchObject({
        value: { status: 'denied', error: { code: 'INVALID_ARGUMENTS' } },
      })
    }
    expect(invoke).not.toHaveBeenCalled()
  })

  it('checks absence and schema drift in the executable tool view', () => {
    const { ctx } = createRuntime()
    expect(() => assertRuntimeToolsAvailable(MONITOR_TOOL_CONTRACT, () => undefined))
      .toThrow('Required tool is unavailable: os_monitor_register')
    expect(() => assertRuntimeToolsAvailable(MONITOR_TOOL_CONTRACT, name => ({
      ...ctx.tools.get(name)!, parameters: { type: 'object', properties: {} },
    }))).toThrow('Tool schema does not match the Skill contract: os_monitor_register')
  })

  it('validates every JSON invocation example against the registered schema', () => {
    const { ctx } = createRuntime()
    const skill = readFileSync(new URL('../skills/event-monitoring/references/monitor-contract-guide.md', import.meta.url), 'utf8')
    const examples = [...skill.matchAll(/```json\s*\n([\s\S]*?)\n```/gu)]
    expect(examples.length).toBeGreaterThanOrEqual(4)
    const schema = ctx.tools.get('os_monitor_register')!.parameters
    for (const example of examples) expect(validateJsonSchemaValue(schema, JSON.parse(example[1]!))).toEqual([])
    // App providers choose their callback primitive types; the runtime must
    // not narrow their versions or states to guessed integer/string types.
    expect(validateJsonSchemaValue(schema, {
      source: 'app_event', event_type: 'state_changed',
      filter: { resource_version: 'v2', state: true, operation_id: 12 },
    })).toEqual([])
  })
})
