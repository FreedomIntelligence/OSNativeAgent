import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { describe, expect, it } from 'vitest'
import { monitorRecoveryMessage, needsMonitorRecovery } from './monitor-recovery.js'

const start = { type: 'turn/start', data: { turn: 1 } }
const call = (name: string, id = 'm1', args: unknown = {}) => ({
  type: 'tool/call', data: { name, callId: id, arguments: args },
})
const result = (status: string, id = 'm1', isError = false) => ({
  type: 'tool/result', data: { message: { content: [{
    type: 'tool-result', toolCallId: id, isError,
    content: [{ type: 'text', text: JSON.stringify({ status }) }],
  }] } },
})
const check = (...events: unknown[]) => needsMonitorRecovery([start, ...events] as SessionEvent[], 1)

describe('bounded monitor recovery', () => {
  it('leaves ordinary turns, reads and successful monitor mutations alone', () => {
    expect(check()).toBe(false)
    expect(check(call('os_monitor_list'), result('failed'))).toBe(false)
    expect(check(call('app_device_control'), result('failed'))).toBe(false)
    expect(check(call('os_monitor_register'), result('success'))).toBe(false)
    expect(check(call('os_monitor_remove'), result('success'))).toBe(false)
  })

  it('covers direct and broker mutations that failed or have an unknown outcome', () => {
    expect(check(call('os_monitor_register'), result('failed'))).toBe(true)
    expect(check(call('os_monitor_remove'), result('success', 'm1', true))).toBe(true)
    expect(check(call('os_monitor_register'))).toBe(true)
    expect(check(call('os_call', 'm1', { capability_id: 'os.monitor.register' }), result('failed'))).toBe(true)
    expect(check(call('os_call', 'm1', { capability_id: 'os.monitor.remove' }), result('failed'))).toBe(true)
    expect(check(call('os_call', 'm1', JSON.stringify({ capability_id: 'os.monitor.register' })), result('failed'))).toBe(true)
    expect(check(call('os_call', 'm1', '{invalid JSON'), result('failed'))).toBe(false)
    expect(check(call('os_call', 'm1', { capability_id: 'notify_user' }), result('failed'))).toBe(false)
  })

  it('treats an unreadable mutation receipt as unknown instead of success', () => {
    expect(check(call('os_monitor_register'), {
      type: 'tool/result', data: { message: { content: [{
        type: 'tool-result', toolCallId: 'm1', isError: false,
        content: [{ type: 'text', text: 'connection closed' }],
      }] } },
    })).toBe(true)
  })

  it('does not hide a failed source behind another successful subscription', () => {
    expect(check(call('os_monitor_register'), result('failed'),
      call('os_monitor_register', 'm2'), result('success', 'm2'))).toBe(true)
  })

  it('runs once even if repair fails, and respects the final delivery check', () => {
    const correction = monitorRecoveryMessage()
    expect(check(call('os_monitor_register'), result('failed'),
      { type: 'user/message', data: correction },
      call('os_monitor_register', 'm2'), result('failed', 'm2'))).toBe(false)
    expect(check(call('os_monitor_register'), result('failed'),
      { type: 'agent/inbox/spliced', data: { inserted: [correction] } })).toBe(false)
    expect(check(call('os_monitor_register'), result('failed'),
      { type: 'user/message', data: { source: { kind: 'android_event_delivery_guard' } } })).toBe(false)
  })

  it('does not revive an interrupted turn or recover an earlier turn failure', () => {
    expect(check(call('os_monitor_register'), result('failed'),
      { type: 'assistant/message', data: { interrupted: true } })).toBe(false)
    expect(needsMonitorRecovery([start, call('os_monitor_register'), result('failed'),
      { type: 'turn/start', data: { turn: 2 } }] as SessionEvent[], 2)).toBe(false)
  })
})
