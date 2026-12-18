import { mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { RollingPollStore, rollingRead, activationMode, type RollingPollSpec } from './rolling-poll.js'

const roots: string[] = []
afterEach(() => roots.splice(0).forEach(root => rmSync(root, { recursive: true, force: true })))
function fixture() {
  const directory = mkdtempSync(join(tmpdir(), 'rolling-')); roots.push(directory)
  const path = join(directory, 'rolling.json')
  const store = new RollingPollStore(path, 'rolling')
  const spec: RollingPollSpec = { capability_id: 'public.shop/readOrder', arguments: { order: 'O1' }, interval_ms: 300_000,
    state_paths: ['/order/status', '/order/eta'] }
  const registration = { source: 'time', event_type: 'deadline_reached', filter: { deadline_at: 1000 }, rolling_poll: spec as any }
  const data = { order: { status: 'in_transit', eta: '2030-01-02T08:00:00Z' }, queried_at: 'yesterday' }
  store.attach('osa_rolling-test', 'mon-1', ['task-1'], registration, spec, data)
  const event = (id: string) => ({ event_id: id, session_id: 'osa_rolling-test', monitor_id: 'mon-1', source: 'time' })
  const read = vi.fn(async () => ({ ...data, queried_at: 'today' }))
  const rearm = vi.fn(async () => ({ status: 'success', data: { monitor_id: 'mon-next' } }))
  const decide = (id: string) => store.decide(event(id), ['task-1'], read, rearm)
  return { path, store, spec, registration, data, event, read, rearm, decide }
}

describe('explicit rolling polling', () => {
  it('keeps reminders and unannotated time checkpoints unchanged', async () => {
    const f = fixture()
    expect(await f.store.decide({ ...f.event('reminder'), monitor_id: 'normal-8am' }, ['task-1'], f.read, f.rearm)).toBeUndefined()
    expect(f.read).not.toHaveBeenCalled()
    expect(activationMode('standard')).toBe('standard')
    expect(() => activationMode('unknown')).toThrow('standard or rolling')
  })

  it('retains the first two checkpoints and suppresses only a verified unchanged later poll', async () => {
    const f = fixture()
    expect(await f.decide('first')).toMatchObject({ suppress: false, reason: 'poll_warmup_checkpoint', details: { checkpoint_number: 1 } })
    expect(await f.decide('second')).toMatchObject({ suppress: false, details: { checkpoint_number: 2 } })
    expect(f.read).not.toHaveBeenCalled()
    expect(await f.decide('third')).toMatchObject({ suppress: true, reason: 'rolling_unchanged_poll', details: {
      public_observation: { order: f.data.order }, next_monitor_id: 'mon-next' } })
    expect(f.read).toHaveBeenCalledTimes(1)
    expect(f.rearm).toHaveBeenCalledWith(f.registration, 300_000)
    await f.decide('third')
    expect(f.rearm).toHaveBeenCalledTimes(1)
  })

  it('wakes on real changes and preserves comparisons across cross-day restart', async () => {
    const f = fixture(); await f.decide('first'); await f.decide('second')
    const restored = new RollingPollStore(f.path, 'rolling')
    f.read.mockResolvedValue({ ...f.data, order: { ...f.data.order, status: 'departed' } })
    expect(await restored.decide(f.event('next_day'), ['task-1'], f.read, f.rearm)).toMatchObject({ suppress: false,
      reason: 'poll_state_changed', details: { public_observation: { order: { status: 'departed' } } } })
    expect(f.rearm).not.toHaveBeenCalled()
  })

  it('does not treat failed or missing observations as no change, or stop after a failed rearm', async () => {
    const f = fixture(); await f.decide('first'); await f.decide('second')
    f.read.mockRejectedValueOnce(new Error('offline'))
    expect(await f.decide('offline')).toMatchObject({ suppress: false, reason: 'poll_observation_unavailable' })
    f.read.mockResolvedValueOnce({} as any)
    expect(await f.decide('missing')).toMatchObject({ suppress: false, reason: 'poll_observation_unavailable' })
    f.rearm.mockResolvedValueOnce({ status: 'failed' } as any)
    expect(await f.decide('rearm-failed')).toMatchObject({ suppress: false, reason: 'poll_rearm_failed' })
  })

  it('notices a state change racing the rearm and a user update invalidates old assumptions', async () => {
    const f = fixture(); await f.decide('first'); await f.decide('second')
    f.rearm.mockImplementationOnce(async () => {
      f.store.attach('osa_rolling-test', 'mon-next', ['task-1'], f.registration, f.spec,
        { ...f.data, order: { ...f.data.order, status: 'arrived' } })
      return { status: 'success', data: { monitor_id: 'mon-next' } }
    })
    expect(await f.decide('raced')).toMatchObject({ suppress: false, reason: 'poll_state_changed_during_rearm' })
    f.store.invalidate('osa_rolling-test')
    expect(await f.decide('new-request')).toMatchObject({ suppress: false, reason: 'poll_context_changed' })
  })

  it('does not let an unannotated or standard-mode registration become a rolling poll', () => {
    const f = fixture()
    expect(f.store.spec({ source: 'time' })).toBeUndefined()
    expect(() => new RollingPollStore(f.path, 'standard').spec(f.registration as any)).toThrow('requires activation mode rolling')
    expect(() => f.store.spec({ ...f.registration, source: 'notification' } as any)).toThrow('time/deadline_reached')
  })

  it('does not resurrect a poll cleared while its public observation was in flight', async () => {
    const f = fixture(); await f.decide('first'); await f.decide('second')
    const pending = Promise.withResolvers<typeof f.data>()
    f.read.mockReturnValueOnce(pending.promise)
    const signal = f.store.signal
    const decision = f.decide('cleared-in-flight')
    f.store.clear()
    pending.resolve(f.data)
    await expect(decision).rejects.toThrow('cleared or disposed')
    expect(signal.aborted).toBe(true)
    expect(f.rearm).not.toHaveBeenCalled()
    expect(f.store.hasPoll(f.event('old-event'))).toBe(false)
  })

  it('uses normal guarded tool execution and rejects writes before issuing a probe', async () => {
    const f = fixture()
    const execute = vi.fn(async () => ({ isError: false, value: { status: 'success', data: f.data } }))
    const descriptor = { capabilityId: f.spec.capability_id, sideEffect: 'none', backend: 'ANDROID_APPFUNCTIONS', requiresUserPresence: false }
    const ctx: any = { osCapabilities: { list: () => [descriptor] }, tools: { execute } }
    const agent: any = { id: 'osa_rolling-test' }, signal = new AbortController().signal
    expect(await rollingRead(ctx, agent, f.spec, 'probe', signal)).toEqual(f.data)
    expect(execute).toHaveBeenCalledWith(expect.objectContaining({ name: 'os_call', agent, signal }))
    descriptor.sideEffect = 'reversible'
    await expect(rollingRead(ctx, agent, f.spec, 'write', signal)).rejects.toThrow('read-only')
    expect(execute).toHaveBeenCalledTimes(1)
  })
})
