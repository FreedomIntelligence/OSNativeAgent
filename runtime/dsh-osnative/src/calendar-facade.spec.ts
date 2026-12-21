import { describe, expect, it } from 'vitest'
import {
  adaptCalendarFacadeResult,
  buildCalendarFacadeCall,
  stableCalendarActionId,
  SYSTEM_DEVICE_TOOL_CALL,
} from './calendar-facade.js'

describe('OS Calendar AppFunction facade', () => {
  it('maps create fields unchanged and injects a stable provider-only operation id', () => {
    const args = {
      toolName: 'create_calendar_event',
      arguments: {
        title: 'Project review',
        start_time: 1_800_000_000_000,
        end_time: 1_800_003_600_000,
        location: 'Room A',
        description: 'Bring the release notes',
      },
    }
    const first = buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, args, 'session-1', 'call-1')!
    const replay = buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, args, 'session-1', 'call-1')!
    expect(first.target).toEqual({
      packageName: 'com.dynamicworld.calendar',
      functionId: 'osnative.calendar.create_event.v1',
    })
    expect(first.actionId).toMatch(/^action-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/)
    expect(first.actionId).toBe(replay.actionId)
    expect(first.parameters).toMatchObject({
      title: 'Project review',
      location: 'Room A',
      description: 'Bring the release notes',
      operation_id: first.actionId,
    })
  })

  it('builds the provider filter for optional search fields', () => {
    const call = buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'search_calendar_event',
      arguments: { event_id: 'event-7', title: 'Flight', start_time: 100, end_time: 200 },
    }, 'session-1', 'call-2')!
    expect(call.actionId).toBeUndefined()
    expect(call.parameters).toEqual({
      start_time: 100,
      end_time: 200,
      filter: { ids: ['event-7'], title: 'Flight' },
    })
  })

  it('supports update and delete but rejects no-op or malformed mutations', () => {
    const update = buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'modify_calendar_event',
      arguments: { event_id: 'event-7', location: 'Room B', expected_version: 2 },
    }, 'session-1', 'call-3')!
    expect(update.target.functionId).toBe('osnative.calendar.update_event.v1')
    expect(() => buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'modify_calendar_event',
      arguments: { event_id: 'event-7', expected_version: 2 },
    }, 'session-1', 'call-4')).toThrow('at least one field to change')
    expect(() => buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'delete_calendar_event',
      arguments: { event_id: 'event-7', benchmark_hint: true },
    }, 'session-1', 'call-5')).toThrow('unsupported Calendar field')
  })

  it('rejects impossible times and incomplete coordinates before adb dispatch', () => {
    expect(() => buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'create_calendar_event',
      arguments: { title: 'x', start_time: 200, end_time: 100 },
    }, 'session-1', 'call-6')).toThrow('end_time must be greater')
    expect(() => buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'create_calendar_event',
      arguments: { title: 'x', start_time: 100, end_time: 200, longitude: 121.5 },
    }, 'session-1', 'call-7')).toThrow('supplied together')
  })

  it('wraps real provider data in the system dispatcher result envelope', () => {
    const call = buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'delete_calendar_event',
      arguments: { event_id: 'event-7' },
    }, 'session-1', 'call-8')!
    const result = adaptCalendarFacadeResult(call, {
      status: 'success',
      backend: 'ADB_SHELL_BRIDGE',
      data: { operation_id: [call.actionId!], status: ['succeeded'] },
      bridge: { system_broker: 'AppFunctionManagerService' },
    })
    expect(result).toMatchObject({
      status: 'success',
      action_id: call.actionId,
      backend: 'ADB_SHELL_BRIDGE',
      data: {
        details: {
          code: 0,
          flags: 0,
          result: { operation_id: [call.actionId!], status: ['succeeded'] },
        },
      },
      bridge: { system_broker: 'AppFunctionManagerService' },
    })
  })

  it('does not intercept another system child or capability', () => {
    expect(buildCalendarFacadeCall(SYSTEM_DEVICE_TOOL_CALL, {
      toolName: 'search_notes', arguments: {},
    }, 'session-1', 'call-9')).toBeUndefined()
    expect(buildCalendarFacadeCall('gui.click', {}, 'session-1', 'call-9')).toBeUndefined()
  })

  it('includes the arguments in the idempotency key', () => {
    const first = stableCalendarActionId('s', 'c', 'create_calendar_event', { title: 'A' })
    const second = stableCalendarActionId('s', 'c', 'create_calendar_event', { title: 'B' })
    expect(first).not.toBe(second)
  })
})
