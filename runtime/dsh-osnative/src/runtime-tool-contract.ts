import { readFileSync } from 'node:fs'
import { assertObjectJsonSchema, type ObjectJsonSchema, type ToolDefinition } from '@deepseek-ai/dsh-tools'
import { canonicalJson, type JsonValue } from './wire.js'

export interface RuntimeToolContract {
  readonly schema_version: 1
  readonly provider: 'ANDROID_OS' | 'OSNATIVE_RUNTIME'
  readonly exposure: 'core'
  readonly tools: readonly {
    readonly name: string
    readonly capability_id: string
    readonly description: string
    readonly side_effect: 'none' | 'reversible'
    readonly parameters: ObjectJsonSchema & Record<string, unknown>
  }[]
}

export class RuntimeToolContractError extends Error {}

export function parseRuntimeToolContract(value: unknown): RuntimeToolContract {
  try {
    if (!isRecord(value) || value.schema_version !== 1 || !['ANDROID_OS', 'OSNATIVE_RUNTIME'].includes(String(value.provider))
      || value.exposure !== 'core' || !Array.isArray(value.tools)
      || value.tools.length === 0 || value.tools.length > 32) throw new Error('invalid runtime tool contract')
    const names = new Set<string>()
    for (const tool of value.tools) {
      if (!isRecord(tool) || typeof tool.name !== 'string' || !/^[a-z][a-z0-9_]*$/u.test(tool.name)
        || names.has(tool.name) || typeof tool.capability_id !== 'string' || !tool.capability_id
        || typeof tool.description !== 'string' || !tool.description
        || (tool.side_effect !== 'none' && tool.side_effect !== 'reversible')) {
        throw new Error('invalid or duplicate runtime tool declaration')
      }
      assertObjectJsonSchema(tool.parameters)
      names.add(tool.name)
    }
    return value as unknown as RuntimeToolContract
  } catch (error: unknown) {
    throw new RuntimeToolContractError(error instanceof Error ? error.message : String(error))
  }
}

/** Check the calling Session's actual executable view, not just Skill prose. */
export function assertRuntimeToolsAvailable(
  contract: RuntimeToolContract,
  get: (name: string) => ToolDefinition | undefined,
): void {
  for (const declared of contract.tools) {
    const registered = get(declared.name)
    if (registered === undefined) throw new RuntimeToolContractError(`Required tool is unavailable: ${declared.name}`)
    if (canonicalJson(registered.parameters as JsonValue) !== canonicalJson(declared.parameters as unknown as JsonValue)) {
      throw new RuntimeToolContractError(`Tool schema does not match the Skill contract: ${declared.name}`)
    }
  }
}

// This file is packaged with the Skill and supplies the model-facing schemas.
// The src/ and compiled lib/ locations both resolve the same adjacent skills/.
export const MONITOR_TOOL_CONTRACT = parseRuntimeToolContract(JSON.parse(readFileSync(
  new URL('../skills/event-monitoring/tool-contract.json', import.meta.url), 'utf8',
)))

export const TASK_TOOL_CONTRACT = parseRuntimeToolContract(JSON.parse(readFileSync(
  new URL('../skills/task-management/tool-contract.json', import.meta.url), 'utf8',
)))

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
