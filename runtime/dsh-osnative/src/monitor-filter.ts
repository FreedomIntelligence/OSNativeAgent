import type { JsonObject } from './wire.js'

// Android remains authoritative. Keep this early, actionable diagnostic in
// sync with MonitorRegistry.FILTER_FIELDS (checked by monitor-filter.spec.ts).
export const MONITOR_FILTER_FIELDS: Readonly<Record<string, readonly string[]>> = {
  notification: ['channel', 'text_pattern', 'notification_handle', 'entity_id', 'change_type'],
  battery: ['threshold_percent', 'direction'],
  power: ['state'],
  network: ['transport', 'validated'],
  screen: ['state'],
  foreground_app: ['package'],
  location: ['latitude', 'longitude', 'radius_m', 'entity_handle'],
  time: ['deadline_at'],
  app_event: ['entity_handle', 'resource_version', 'state', 'operation_id'],
}

export function monitorFilterError(args: JsonObject): JsonObject | undefined {
  const source = typeof args.source === 'string' ? args.source : ''
  const allowed = Object.hasOwn(MONITOR_FILTER_FIELDS, source) ? MONITOR_FILTER_FIELDS[source] : undefined
  const filter = args.filter
  if (!allowed || !filter || typeof filter !== 'object' || Array.isArray(filter)) return
  const invalid = Object.keys(filter).filter(field => source === 'app_event'
    ? !/^[a-z][a-z0-9_]{0,63}$/u.test(field) || /password|passwd|secret|token|cookie|authorization|card|otp/u.test(field)
    : !allowed.includes(field))
  if (invalid.length === 0) return
  const hint = source === 'app_event'
    ? 'Use only documented public callback fields with safe snake_case names; credentials are not filter fields.'
    : `Allowed filter fields for source=${source}: ${allowed.join(', ')}.`
  const packageHint = invalid.includes('package') || invalid.includes('package_name')
    ? ' Scope the emitting App with top-level package_name, not filter.package or filter.package_name. filter.package is valid for foreground_app.'
    : ''
  return {
    status: 'failed', backend: 'OSNATIVE_MONITOR_CONTRACT',
    error: { code: 'INVALID_ARGUMENTS', retryable: false,
      message: `Unsupported filter fields for source=${source}: ${invalid.join(', ')}. ${hint}${packageHint}` },
    source, invalid_fields: invalid,
    ...(source === 'app_event' ? {} : { allowed_filter_fields: [...allowed] }),
  }
}
