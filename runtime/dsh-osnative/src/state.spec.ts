import { Context } from '@deepseek-ai/cordis'
import { describe, expect, it, vi } from 'vitest'
import type { JsonObject } from './wire.js'
import { AndroidStateContextService, AndroidStateProjection } from './state.js'

const initial: JsonObject = {
  state_instance_id: 'state_test',
  revision: 1,
  clock_epoch: 0,
  observed_at: '2026-08-28T08:00:00Z',
  device_elapsed_realtime_ms: 1_000,
  state: {
    observed_at: '2026-08-28T08:00:00Z',
    time_locale: { time: '2026-08-28T16:00:00+08:00', utc_time: '2026-08-28T08:00:00Z', timezone: 'Asia/Shanghai' },
    battery: { percent: 80, charging: false },
    foreground_app: { package: 'com.example.home' },
  },
}

describe('AndroidStateProjection', () => {
  it('projects one initial snapshot and then remains quiet at the same revision', () => {
    const projection = new AndroidStateProjection()
    expect(projection.acceptSnapshot(initial)).toBe('accepted')
    const message = projection.messageAfter(undefined)
    expect(message?.source).toMatchObject({
      kind: 'android_os_state',
      form: 'snapshot',
      revision: 1,
    })
    expect(message?.content[0]).toMatchObject({ type: 'text' })
    expect(projection.messageAfter({ instanceId: 'state_test', revision: 1, clockEpoch: 0 })).toBeUndefined()
  })

  it('combines contiguous deltas without repeating unchanged state', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot(initial)
    expect(projection.acceptDelta({
      state_instance_id: 'state_test',
      revision: 2,
      clock_epoch: 0,
      observed_at: '2026-08-28T08:01:00Z',
      device_elapsed_realtime_ms: 61_000,
      reason: 'battery_changed',
      changed: { battery: { percent: 79, charging: false } },
    })).toBe('accepted')
    expect(projection.acceptDelta({
      state_instance_id: 'state_test',
      revision: 3,
      clock_epoch: 0,
      observed_at: '2026-08-28T08:01:01Z',
      device_elapsed_realtime_ms: 62_000,
      reason: 'foreground_app_changed',
      changed: { foreground_app: { package: 'com.example.calendar' } },
    })).toBe('accepted')

    const message = projection.messageAfter({ instanceId: 'state_test', revision: 1, clockEpoch: 0 })
    expect(message?.source).toMatchObject({ form: 'delta', revision: 3 })
    const block = message?.content[0]
    expect(block?.type).toBe('text')
    if (block?.type !== 'text') throw new Error('expected text state context')
    expect(block.text).toContain('"percent":79')
    expect(block.text).toContain('com.example.calendar')
    expect(block.text).not.toContain('com.example.home')
  })

  it('requires a reconnect snapshot when a revision is missing', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot(initial)
    expect(projection.acceptDelta({
      state_instance_id: 'state_test',
      revision: 3,
      clock_epoch: 0,
      observed_at: '2026-08-28T08:01:00Z',
      device_elapsed_realtime_ms: 61_000,
      reason: 'network_changed',
      changed: { network: { connected: false } },
    })).toBe('resync_required')
    expect(projection.messageAfter({ instanceId: 'state_test', revision: 1, clockEpoch: 0 })).toBeUndefined()
  })

  it('replaces the complete projected state after a clock discontinuity', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot(initial)
    projection.acceptDelta({
      state_instance_id: 'state_test',
      revision: 2,
      clock_epoch: 1,
      observed_at: '2026-09-18T08:00:00Z',
      device_elapsed_realtime_ms: 2_000,
      reason: 'time_changed',
      full_state: true,
      changed: {
        observed_at: '2026-09-18T08:00:00Z',
        time_locale: { time: '2026-09-18T16:00:00+08:00', timezone: 'Asia/Shanghai' },
        location: { available: false },
      },
      clock_discontinuity: {
        previous_device_time: '2026-08-28T08:00:01Z',
        current_device_time: '2026-09-18T08:00:00Z',
        jump_ms: 1_814_399_000,
      },
    })
    const message = projection.messageAfter({ instanceId: 'state_test', revision: 1, clockEpoch: 0 })
    expect(message?.source).toMatchObject({ form: 'snapshot', revision: 2, clockEpoch: 1 })
    const block = message?.content[0]
    if (block?.type !== 'text') throw new Error('expected text state context')
    expect(block.text).toContain('2026-09-18')
    expect(block.text).not.toContain('2026-08-28')
    expect(block.text).not.toContain('"battery"')
  })

  it('requires resync when an older producer sends a partial clock-epoch delta', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot(initial)
    expect(projection.acceptDelta({
      state_instance_id: 'state_test', revision: 2, clock_epoch: 1,
      observed_at: '2027-07-10T01:00:00Z', device_elapsed_realtime_ms: 2_000,
      reason: 'time_changed',
      changed: { time_locale: { time: '2027-07-10T09:00:00+08:00' } },
    })).toBe('resync_required')
    expect(projection.messageAfter({ instanceId: 'state_test', revision: 1, clockEpoch: 0 })).toBeUndefined()
  })

  it('drops prior-epoch sensor timestamps on both forward and backward jumps', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot({
      ...initial,
      state: { ...initial.state as JsonObject, location: { sampled_at: '2026-08-28T08:00:00Z' } },
    })
    for (const [index, at] of ['2027-07-10T01:00:00Z', '2026-11-12T08:00:00Z'].entries()) {
      expect(projection.acceptDelta({
        state_instance_id: 'state_test', revision: index + 2, clock_epoch: index + 1,
        observed_at: at, device_elapsed_realtime_ms: 2_000 + index * 1_000, reason: 'time_changed',
        full_state: true,
        changed: { observed_at: at, time_locale: { time: at }, location: { available: false } },
      })).toBe('accepted')
      const block = projection.messageAfter(undefined)?.content[0]
      if (block?.type !== 'text') throw new Error('expected state message')
      const state = JSON.parse(block.text.split('State: ')[1]!) as JsonObject
      expect(state.observed_at).toBe(at)
      expect(state.location).toEqual({ available: false })
    }
  })

  it('preserves a newer clock epoch when a late frame claims a higher revision', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot({ ...initial, clock_epoch: 2 })
    expect(projection.acceptSnapshot({ ...initial, revision: 2, clock_epoch: 1 })).toBe('ignored')
    expect(projection.acceptDelta({
      state_instance_id: 'state_test', revision: 2, clock_epoch: 1,
      observed_at: initial.observed_at!, device_elapsed_realtime_ms: 2_000,
      reason: 'time_changed', full_state: true, changed: initial.state!,
    })).toBe('resync_required')
  })

  it('detects an incoherent latest projection even after a previously fresh snapshot', () => {
    const projection = new AndroidStateProjection()
    projection.acceptSnapshot(initial)
    projection.requireFreshClock()
    projection.acceptDelta({
      state_instance_id: 'state_test', revision: 2, clock_epoch: 0,
      observed_at: '2026-08-28T08:25:45Z', device_elapsed_realtime_ms: 1_546_000,
      reason: 'foreground_app_changed', changed: { foreground_app: { package: 'com.example.notes' } },
    })
    expect(() => projection.requireFreshClock()).toThrow('inconsistent device-clock timestamps')
  })
})

describe('fresh state before a model step', () => {
  function fixture() {
    const ctx = new Context()
    const request = vi.fn()
    ctx.provide('osAndroid', { request, onFrame: vi.fn(() => () => undefined), send: vi.fn() })
    return { service: new AndroidStateContextService(ctx), request }
  }

  function frame(type: string, revision: number, at: string, data: JsonObject) {
    return {
      type,
      body: {
        state_instance_id: 'state_test', revision, clock_epoch: 0,
        observed_at: at, device_elapsed_realtime_ms: revision * 1_000, reason: 'agent_step',
        [type === 'system.state.snapshot' ? 'state' : 'changed']: {
          observed_at: at, time_locale: { time: at, utc_time: at }, ...data,
        },
      },
    }
  }

  it('waits for a fresh Android receipt and recovers a missing initial snapshot', async () => {
    const f = fixture()
    f.request.mockResolvedValueOnce(frame('system.state.delta', 2, '2027-07-10T01:00:00Z', {}))
      .mockResolvedValueOnce(frame('system.state.snapshot', 3, '2027-07-10T01:00:00Z', {}))
    await f.service.refresh()
    expect(f.request.mock.calls.map(call => call[0])).toEqual(['system.state.refresh', 'system.state.resync'])
    f.request.mockResolvedValueOnce(frame('system.state.delta', 4, '2027-07-10T01:25:45Z', {}))
    await f.service.refresh()
    expect(f.request.mock.calls).toHaveLength(3)
  })

  it('rejects a fresh envelope that still contains a cached device time', async () => {
    const f = fixture()
    f.request.mockResolvedValue(frame('system.state.snapshot', 1, '2027-07-10T01:25:45Z', {
      time_locale: { time: '2027-07-10T01:00:00Z', utc_time: '2027-07-10T01:00:00Z' },
    }))
    await expect(f.service.refresh()).rejects.toThrow('inconsistent device-clock timestamps')
  })

  it('propagates a failed refresh without treating cached state as a fresh observation', async () => {
    const f = fixture()
    f.request.mockRejectedValue(new Error('Android offline'))
    await expect(f.service.refresh()).rejects.toThrow('Android offline')
  })

  it('forwards model-turn cancellation to every refresh request', async () => {
    const f = fixture()
    const controller = new AbortController()
    f.request.mockResolvedValueOnce(frame('system.state.delta', 2, '2027-07-10T01:00:00Z', {}))
      .mockResolvedValueOnce(frame('system.state.snapshot', 3, '2027-07-10T01:00:00Z', {}))
    await f.service.refresh(controller.signal)
    expect(f.request.mock.calls.map(call => call[3].signal)).toEqual([controller.signal, controller.signal])
  })
})
