import { createHash } from 'node:crypto'
import { canonicalJson, type JsonObject, type JsonValue } from './wire.js'

export const SYSTEM_DEVICE_TOOL_CALL = 'os.device_tools.call_device_tool.v1'
export const CALENDAR_PROVIDER_PACKAGE = 'com.dynamicworld.calendar'

export interface CalendarFacadeTarget {
  readonly packageName: typeof CALENDAR_PROVIDER_PACKAGE
  readonly functionId: string
}

export interface CalendarFacadeCall {
  readonly toolName: string
  readonly target: CalendarFacadeTarget
  readonly parameters: JsonObject
  readonly actionId?: string
}

const FUNCTIONS: Readonly<Record<string, string>> = {
  create_calendar_event: 'osnative.calendar.create_event.v1',
  search_calendar_event: 'osnative.calendar.query_events.v1',
  modify_calendar_event: 'osnative.calendar.update_event.v1',
  delete_calendar_event: 'osnative.calendar.delete_event.v1',
}

const CREATE_FIELDS = new Set([
  'title', 'start_time', 'end_time', 'location', 'longitude', 'latitude', 'description',
  'time_zone', 'calendar_name', 'recurrence_rule', 'excluded_dates', 'attendee',
  'reminder_time', 'is_all_day', 'identifier', 'type',
])
const UPDATE_FIELDS = new Set([
  'event_id', 'expected_version', 'title', 'start_time', 'end_time', 'location',
  'longitude', 'latitude', 'description', 'time_zone', 'calendar_name',
  'recurrence_rule', 'excluded_dates', 'attendee', 'reminder_time', 'is_all_day',
  'identifier', 'type', 'edit_scope',
])
const MUTABLE_UPDATE_FIELDS = new Set([...UPDATE_FIELDS].filter(field =>
  field !== 'event_id' && field !== 'expected_version' && field !== 'edit_scope'))
const SEARCH_FIELDS = new Set(['start_time', 'end_time', 'event_id', 'title'])
const DELETE_FIELDS = new Set(['event_id', 'expected_version'])

/**
 * Maps the single model-facing OS Calendar contract to the installed Calendar
 * provider. The mapping is compiled and closed: neither the model nor a
 * benchmark manifest can select an arbitrary package or AppFunction id.
 */
export function buildCalendarFacadeCall(
  capabilityId: string,
  args: JsonObject,
  sessionId: string,
  callId: string,
): CalendarFacadeCall | undefined {
  if (capabilityId !== SYSTEM_DEVICE_TOOL_CALL) return undefined
  const toolName = args.toolName
  if (typeof toolName !== 'string' || FUNCTIONS[toolName] === undefined) return undefined
  const input = requireObject(args.arguments, 'arguments')
  const target = {
    packageName: CALENDAR_PROVIDER_PACKAGE,
    functionId: FUNCTIONS[toolName]!,
  } as const

  if (toolName === 'search_calendar_event') {
    assertAllowed(input, SEARCH_FIELDS)
    optionalInteger(input, 'start_time')
    optionalInteger(input, 'end_time')
    optionalString(input, 'event_id', 200)
    optionalString(input, 'title', 300)
    assertIncreasingWindow(input)
    const parameters: JsonObject = {}
    if (input.start_time !== undefined) parameters.start_time = input.start_time
    if (input.end_time !== undefined) parameters.end_time = input.end_time
    const filter: JsonObject = {}
    if (typeof input.event_id === 'string') filter.ids = [input.event_id]
    if (typeof input.title === 'string') filter.title = input.title
    if (Object.keys(filter).length > 0) parameters.filter = filter
    return { toolName, target, parameters }
  }

  const allowed = toolName === 'create_calendar_event'
    ? CREATE_FIELDS
    : toolName === 'modify_calendar_event'
      ? UPDATE_FIELDS
      : DELETE_FIELDS
  assertAllowed(input, allowed)

  if (toolName === 'create_calendar_event') {
    requiredString(input, 'title', 300)
    requiredInteger(input, 'start_time')
    requiredInteger(input, 'end_time')
    validateCommonEventFields(input)
    assertIncreasingWindow(input)
  } else if (toolName === 'modify_calendar_event') {
    requiredString(input, 'event_id', 200)
    optionalVersion(input)
    validateCommonEventFields(input)
    if (![...MUTABLE_UPDATE_FIELDS].some(field => input[field] !== undefined)) {
      throw new Error('modify_calendar_event requires at least one field to change')
    }
    assertIncreasingWindow(input)
  } else {
    requiredString(input, 'event_id', 200)
    optionalVersion(input)
  }

  const actionId = stableCalendarActionId(sessionId, callId, toolName, input)
  return {
    toolName,
    target,
    parameters: { ...input, operation_id: actionId },
    actionId,
  }
}

/** Re-wrap AppFunction output in the frozen OS dispatcher compatibility envelope. */
export function adaptCalendarFacadeResult(
  call: CalendarFacadeCall,
  result: JsonObject,
): JsonObject {
  if (result.status !== 'success') return result
  const providerData = isObject(result.data) ? result.data : {}
  return {
    ...result,
    ...(call.actionId === undefined ? {} : { action_id: call.actionId }),
    data: {
      details: {
        code: 0,
        flags: 0,
        result: providerData,
      },
    },
  }
}

/** Stable across the runtime's one automatic retry, but scoped to one Session call. */
export function stableCalendarActionId(
  sessionId: string,
  callId: string,
  toolName: string,
  args: JsonObject,
): string {
  const hex = createHash('sha256')
    .update(sessionId)
    .update('\u0000')
    .update(callId)
    .update('\u0000')
    .update(toolName)
    .update('\u0000')
    .update(canonicalJson(args))
    .digest('hex')
    .slice(0, 32)
  return `action-${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

function validateCommonEventFields(value: JsonObject): void {
  optionalString(value, 'title', 300)
  optionalInteger(value, 'start_time')
  optionalInteger(value, 'end_time')
  optionalString(value, 'location', 1_000, true)
  optionalString(value, 'description', 4_000, true)
  optionalString(value, 'time_zone', 100)
  optionalString(value, 'calendar_name', 200)
  optionalString(value, 'recurrence_rule', 500, true)
  optionalString(value, 'identifier', 500, true)
  optionalEnum(value, 'type', new Set(['NORMAL', 'IMPORTANT']))
  optionalEnum(value, 'edit_scope', new Set(['series', 'instance']))
  optionalBoolean(value, 'is_all_day')
  optionalStringArray(value, 'attendee', 200, 200)
  optionalIntegerArray(value, 'reminder_time', 100)
  optionalIntegerArray(value, 'excluded_dates', 1_000)
  optionalCoordinate(value, 'longitude', -180, 180)
  optionalCoordinate(value, 'latitude', -90, 90)
  if ((value.longitude === undefined) !== (value.latitude === undefined)) {
    throw new Error('longitude and latitude must be supplied together')
  }
}

function assertIncreasingWindow(value: JsonObject): void {
  if (typeof value.start_time === 'number' && typeof value.end_time === 'number'
    && value.end_time <= value.start_time) {
    throw new Error('end_time must be greater than start_time')
  }
}

function optionalVersion(value: JsonObject): void {
  optionalInteger(value, 'expected_version')
  if (typeof value.expected_version === 'number' && value.expected_version < 0) {
    throw new Error('expected_version must be non-negative')
  }
}

function assertAllowed(value: JsonObject, allowed: ReadonlySet<string>): void {
  const unknown = Object.keys(value).filter(key => !allowed.has(key))
  if (unknown.length > 0) throw new Error(`unsupported Calendar field: ${unknown[0]}`)
}

function requireObject(value: JsonValue | undefined, name: string): JsonObject {
  if (!isObject(value)) throw new Error(`${name} must be an object`)
  return value
}

function requiredString(value: JsonObject, name: string, maximum: number): void {
  const field = value[name]
  if (typeof field !== 'string' || field.trim().length === 0 || field.length > maximum) {
    throw new Error(`${name} must be a non-empty string of at most ${maximum} characters`)
  }
}

function optionalString(
  value: JsonObject,
  name: string,
  maximum: number,
  allowEmpty = false,
): void {
  const field = value[name]
  if (field === undefined) return
  if (typeof field !== 'string' || field.length > maximum || (!allowEmpty && field.trim().length === 0)) {
    throw new Error(`${name} must be ${allowEmpty ? 'a' : 'a non-empty'} string of at most ${maximum} characters`)
  }
}

function requiredInteger(value: JsonObject, name: string): void {
  optionalInteger(value, name)
  if (value[name] === undefined) throw new Error(`${name} is required`)
}

function optionalInteger(value: JsonObject, name: string): void {
  const field = value[name]
  if (field !== undefined && (typeof field !== 'number' || !Number.isSafeInteger(field))) {
    throw new Error(`${name} must be a safe integer`)
  }
}

function optionalCoordinate(value: JsonObject, name: string, minimum: number, maximum: number): void {
  const field = value[name]
  if (field !== undefined && (typeof field !== 'number' || !Number.isFinite(field)
    || field < minimum || field > maximum)) {
    throw new Error(`${name} must be between ${minimum} and ${maximum}`)
  }
}

function optionalBoolean(value: JsonObject, name: string): void {
  const field = value[name]
  if (field !== undefined && typeof field !== 'boolean') throw new Error(`${name} must be a boolean`)
}

function optionalEnum(value: JsonObject, name: string, allowed: ReadonlySet<string>): void {
  const field = value[name]
  if (field !== undefined && (typeof field !== 'string' || !allowed.has(field))) {
    throw new Error(`${name} is not an allowed value`)
  }
}

function optionalStringArray(value: JsonObject, name: string, maximumCount: number, maximumLength: number): void {
  const field = value[name]
  if (field === undefined) return
  if (!Array.isArray(field) || field.length > maximumCount
    || field.some(item => typeof item !== 'string' || item.length === 0 || item.length > maximumLength)) {
    throw new Error(`${name} must be an array of non-empty strings`)
  }
}

function optionalIntegerArray(value: JsonObject, name: string, maximumCount: number): void {
  const field = value[name]
  if (field === undefined) return
  if (!Array.isArray(field) || field.length > maximumCount
    || field.some(item => typeof item !== 'number' || !Number.isSafeInteger(item))) {
    throw new Error(`${name} must be an array of safe integers`)
  }
}

function isObject(value: JsonValue | undefined): value is JsonObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
