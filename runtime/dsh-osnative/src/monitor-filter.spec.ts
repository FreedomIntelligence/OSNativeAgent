import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { MONITOR_FILTER_FIELDS, monitorFilterError } from './monitor-filter.js'

describe('source-specific monitor diagnostics', () => {
  it('explains the notification package error without rewriting or exposing argument values', () => {
    const args = { source: 'notification', package_name: 'org.example.correct', filter: { package: 'org.example.other' } }
    expect(monitorFilterError(args)).toMatchObject({ error: { code: 'INVALID_ARGUMENTS', message: expect.stringContaining('top-level package_name') },
      invalid_fields: ['package'], allowed_filter_fields: ['channel', 'text_pattern', 'notification_handle', 'entity_id', 'change_type'] })
    expect(JSON.stringify(monitorFilterError(args))).not.toContain('org.example.other')
    expect(args.filter.package).toBe('org.example.other')
    expect(monitorFilterError({ source: 'notification', package_name: 'org.example.correct', filter: {} })).toBeUndefined()
  })

  it('keeps foreground packages and documented callback fields valid, while rejecting credential fields', () => {
    expect(monitorFilterError({ source: 'foreground_app', filter: { package: 'org.example.app' } })).toBeUndefined()
    expect(monitorFilterError({ source: 'app_event', filter: { package: 'org.example.app', stock_available: true } })).toBeUndefined()
    expect(monitorFilterError({ source: 'app_event', filter: { access_token: 'not-logged' } })).toMatchObject({ invalid_fields: ['access_token'] })
    expect(monitorFilterError({ source: 'time', filter: { text_pattern: 'later' } })).toMatchObject({ allowed_filter_fields: ['deadline_at'] })
  })

  it.each(['unknown', 'constructor', '__proto__'])('leaves invalid source %s to the authoritative source validator', source => {
    expect(monitorFilterError({ source, filter: { package: 'org.example.app' } })).toBeUndefined()
  })

  it('keeps the early field validation aligned with the Android authority', () => {
    const android = readFileSync(new URL('../../../apps/osagent/app/src/main/kotlin/org/osnative/agent/monitor/MonitorRegistry.kt', import.meta.url), 'utf8')
    const fields = android.split('private val FILTER_FIELDS = mapOf(')[1]!.split('\n        )')[0]!
    const parsed = Object.fromEntries([...fields.matchAll(/"([a-z_]+)" to setOf\(([^)]+)\)/gu)]
      .map(m => [m[1], [...m[2]!.matchAll(/"([a-z_]+)"/gu)].map(f => f[1])]))
    expect(parsed).toEqual(MONITOR_FILTER_FIELDS)
  })
})
