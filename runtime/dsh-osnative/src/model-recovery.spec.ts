import { Context } from '@deepseek-ai/cordis'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ModelRecoveryService, modelRetrySettings, recoverableFailure } from './model-recovery.js'

const services: ModelRecoveryService[] = []
afterEach(async () => {
  await Promise.all(services.splice(0).map(service => service.dispose()))
  vi.useRealTimers()
})

function fixture(wait = 1000) {
  vi.useFakeTimers()
  const ctx = new Context()
  const flush = vi.fn(async () => undefined)
  ctx.provide('sessions', { flush })
  const registration = vi.spyOn(ctx, 'on')
  const service = new ModelRecoveryService(ctx, wait)
  services.push(service)
  const hook = registration.mock.calls.find(args => args[0] === 'agent/request-error')![1] as Function
  const original = { type: 'user/message', data: { content: 'original task' } }
  const events = [original] as { type: string; data: Record<string, unknown> }[]
  const query = vi.fn(() => { throw new Error('recovery must not resubmit a Query') })
  const tool = vi.fn(() => { throw new Error('recovery must not dispatch tools') })
  const agent = { id: 'osa_recovery_fixture', followup: query, steer: query, send: query,
    session: { events, append(type: string, data: Record<string, unknown>) { events.push({ type, data }) } } }
  const abort = new AbortController()
  const payload = { agent, turn: 2, step: 7, provider: 'fixture',
    failure: { code: 'EMPTY_RESPONSE', message: 'empty' }, signal: abort.signal }
  const start = (code = 'EMPTY_RESPONSE', next = async () => undefined, message = 'empty') => hook({
    ...payload, failure: { ...payload.failure, code, message },
  }, next)
  return { service, flush, events, original, query, tool, abort, start }
}

describe('live model request recovery', () => {
  it('retains the same turn and prior transcript while waiting, then retries without injecting a Query or tool', async () => {
    const f = fixture()
    const result = f.start()
    await vi.advanceTimersByTimeAsync(0)
    expect(f.service.status()).toMatchObject({ checkpoint_scope: 'live_process_only', pending: [
      { session_id: 'osa_recovery_fixture', turn: 2, step: 7, code: 'EMPTY_RESPONSE', recovery: 1 },
    ] })
    expect(f.flush).toHaveBeenCalledOnce()
    await vi.advanceTimersByTimeAsync(999)
    expect(f.service.status().pending).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(1)
    expect(await result).toEqual({ kind: 'retry' })
    expect(f.events[0]).toBe(f.original)
    expect(f.events.map(event => event.type)).toEqual(['user/message', 'llm/recovery-wait', 'llm/recovery-started'])
    expect(f.query).not.toHaveBeenCalled()
    expect(f.tool).not.toHaveBeenCalled()
    expect(f.flush).toHaveBeenCalledTimes(2)
    expect(f.service.status().pending).toEqual([])
  })

  it('can resume a pending request immediately exactly once', async () => {
    const f = fixture()
    const result = f.start()
    await vi.advanceTimersByTimeAsync(0)
    expect(f.service.resumeNow()).toBe(1)
    expect(f.service.resumeNow()).toBe(0)
    expect(await result).toEqual({ kind: 'retry' })
    await vi.advanceTimersByTimeAsync(5000)
    expect(f.events.filter(event => event.type === 'llm/recovery-started')).toHaveLength(1)
  })

  it('drains canceled waits without a late retry after clear or stop', async () => {
    const f = fixture()
    const result = f.start()
    await vi.advanceTimersByTimeAsync(0)
    f.abort.abort()
    expect(await result).toBeUndefined()
    await vi.advanceTimersByTimeAsync(5000)
    expect(f.service.resumeNow()).toBe(0)
    expect(f.events.some(event => event.type === 'llm/recovery-started')).toBe(false)
  })

  it('does not take over a retry already owned by the normal retry executor', async () => {
    const f = fixture()
    expect(await f.start('EMPTY_RESPONSE', async () => ({ kind: 'retry' }))).toEqual({ kind: 'retry' })
    expect(f.events).toEqual([f.original])
  })

  it.each(['INVALID_REQUEST', 'PI_AI_ERROR'])('keeps unclassified or invalid %s failures terminal', async code => {
    const f = fixture()
    expect(await f.start(code)).toBeUndefined()
    expect(f.service.status().pending).toEqual([])
  })

  it('recovers a gateway upstream failure reported only by request id, a bounded number of times', async () => {
    const f = fixture()
    const gateway = 'OpenAI error (request id: 202611030749223186685448268d9d6VkiAeBss)'
    const result = f.start('PI_AI_ERROR', async () => undefined, gateway)
    await vi.advanceTimersByTimeAsync(1000)
    expect(await result).toEqual({ kind: 'retry' })
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: gateway }, 3)).toBe(false)
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: 'OpenAI error (request id: x): content policy' })).toBe(false)
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: 'Upstream service temporarily unavailable (request id: 2026a)' })).toBe(true)
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: '分组 Azure高级 下模型 gpt-5.6-terra 当前上游繁忙，已完成渠道重试，请稍后重试 (request id: 2026b)' })).toBe(true)
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: 'Your request was rejected by the content filter (request id: 2026c)' })).toBe(false)
    expect(recoverableFailure({ code: 'PI_AI_ERROR', message: 'upstream busy, no request id' })).toBe(false)
    expect(recoverableFailure({ code: 'INVALID_REQUEST', message: gateway })).toBe(false)
  })

  it('stops recovering an empty response after a bounded number of waits', () => {
    expect(recoverableFailure({ code: 'EMPTY_RESPONSE', message: 'empty' }, 0)).toBe(true)
    expect(recoverableFailure({ code: 'EMPTY_RESPONSE', message: 'empty' }, 1)).toBe(true)
    expect(recoverableFailure({ code: 'EMPTY_RESPONSE', message: 'empty' }, 2)).toBe(false)
    // Transport-level failures keep unbounded recovery.
    expect(recoverableFailure({ code: 'TIMEOUT', message: 't' }, 50)).toBe(true)
    expect(recoverableFailure({ code: 'CONTENT_FILTER', message: 'Provider finish_reason: content_filter' }, 50)).toBe(true)
  })

  it('keeps the previous bounded behavior when recovery is disabled', async () => {
    const f = fixture(0)
    expect(await f.start()).toBeUndefined()
    expect(f.events).toEqual([f.original])
  })

  it('releases the checkpoint if durable event persistence fails', async () => {
    const f = fixture()
    f.flush.mockRejectedValueOnce(new Error('disk fixture'))
    await expect(f.start()).rejects.toThrow('disk fixture')
    expect(f.service.status().pending).toEqual([])
  })
})

describe('request retry environment', () => {
  it('preserves old defaults and accepts explicit longer limits', () => {
    expect(modelRetrySettings({})).toEqual({ max_retries: 10, first_request_timeout_s: 120,
      retry_request_timeout_s: 150, recovery_wait_s: 0 })
    expect(modelRetrySettings({ OSA_MODEL_MAX_RETRIES: '20', OSA_MODEL_FIRST_REQUEST_TIMEOUT_S: '150',
      OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: '180', OSA_MODEL_RECOVERY_WAIT_S: '300' })).toEqual({
      max_retries: 20, first_request_timeout_s: 150, retry_request_timeout_s: 180, recovery_wait_s: 300 })
  })
  it.each([{ OSA_MODEL_MAX_RETRIES: '101' }, { OSA_MODEL_FIRST_REQUEST_TIMEOUT_S: '0' },
    { OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: 'NaN' }, { OSA_MODEL_RECOVERY_WAIT_S: '-1' }])('rejects malformed limits %j', env => {
    expect(() => modelRetrySettings(env)).toThrow()
  })
})
