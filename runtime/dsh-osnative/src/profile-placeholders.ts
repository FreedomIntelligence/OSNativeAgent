import type { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import type { JsonObject, JsonValue } from './wire.js'
import type {} from './sessions.js'

/**
 * Saved personal values reach an App call without passing through the model.
 *
 * The model writes `{profile:passport_number}` in any string argument of an
 * AppFunction, including inside a JSON-encoded argument such as `request_json`.
 * The runtime asks Android for those fields, substitutes them just before the
 * App call, and masks them again in the App's result before the model sees it.
 */
export const PROFILE_RESOLVE_CAPABILITY = 'os.personal_profile.resolve'
const PLACEHOLDER = /\{profile:([a-z][a-z0-9_]{0,63})\}/gu
const MAX_FIELDS = 16

export function profileFieldsIn(value: JsonValue): string[] {
  const fields = new Set<string>()
  const visit = (node: JsonValue): void => {
    if (typeof node === 'string') for (const match of node.matchAll(PLACEHOLDER)) fields.add(match[1]!)
    else if (Array.isArray(node)) node.forEach(visit)
    else if (node !== null && typeof node === 'object') Object.values(node).forEach(visit)
  }
  visit(value)
  return [...fields].sort()
}

/** Replace placeholders; a string holding JSON is parsed so values are encoded correctly. */
export function substituteProfile(value: JsonValue, values: Readonly<Record<string, string>>): JsonValue {
  if (typeof value === 'string') {
    if (!value.includes('{profile:')) return value
    try {
      const parsed: unknown = JSON.parse(value)
      if (parsed !== null && typeof parsed === 'object') return JSON.stringify(substituteProfile(parsed as JsonValue, values))
    } catch { /* plain text */ }
    return value.replace(PLACEHOLDER, (whole, name: string) => values[name] ?? whole)
  }
  if (Array.isArray(value)) return value.map(item => substituteProfile(item, values))
  if (value !== null && typeof value === 'object') {
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [key, substituteProfile(item, values)]))
  }
  return value
}

/** Replace any resolved value an App echoes back with its placeholder name. */
export function maskProfileValues(value: JsonValue, values: Readonly<Record<string, string>>): JsonValue {
  const secrets = Object.entries(values).filter(([, secret]) => secret.length >= 3).sort((a, b) => b[1].length - a[1].length)
  const mask = (node: JsonValue): JsonValue => {
    if (typeof node === 'string') {
      let text = node
      for (const [name, secret] of secrets) text = text.split(secret).join(`[profile:${name}]`)
      return text
    }
    if (Array.isArray(node)) return node.map(mask)
    if (node !== null && typeof node === 'object') return Object.fromEntries(Object.entries(node).map(([key, item]) => [key, mask(item)]))
    return node
  }
  return mask(value)
}

/** Ask Android for raw field values. Only the runtime calls this; the model cannot. */
export async function resolveProfileValues(ctx: Context, exec: ToolRunContext, fields: readonly string[]):
  Promise<{ values: Record<string, string> } | { error: JsonObject }> {
  if (fields.length > MAX_FIELDS) return { error: failure('INVALID_ARGUMENTS', `Use at most ${MAX_FIELDS} profile fields in one call`) }
  try {
    const response = await ctx.osAndroid.request('tool.call', {
      session_id: String(exec.agent?.id),
      call_id: `${String(exec.callId)}:profile`,
      capability_id: PROFILE_RESOLVE_CAPABILITY,
      arguments: { fields: [...fields] },
    }, ['tool.result'], { signal: exec.signal, timeoutMs: 30_000 })
    const result = response.body.result as JsonObject | undefined
    const data = result?.data as JsonObject | undefined
    const values = data?.values as JsonObject | undefined
    if (result?.status !== 'success' || !values || typeof values !== 'object') {
      const error = (result?.error ?? {}) as JsonObject
      return { error: failure(String(error.code ?? 'PROFILE_FIELD_UNAVAILABLE'),
        `Saved profile fields could not be resolved: ${String(error.message ?? fields.join(', '))}. Check the names with system_personal_profile_list.`) }
    }
    const resolved: Record<string, string> = {}
    for (const name of fields) {
      if (typeof values[name] !== 'string') return { error: failure('PROFILE_FIELD_UNAVAILABLE', `Profile field is unavailable: ${name}`) }
      resolved[name] = values[name] as string
    }
    return { values: resolved }
  } catch (error: unknown) {
    return { error: failure('PROFILE_RESOLVE_FAILED', error instanceof Error ? error.message : String(error), true) }
  }
}

function failure(code: string, message: string, retryable = false): JsonObject {
  return { status: 'failed', error: { code, message, retryable } }
}
