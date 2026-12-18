import { afterEach, describe, expect, it, vi } from 'vitest'
import { createHash } from 'node:crypto'
import { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { validateJsonSchemaValue } from '@deepseek-ai/dsh-tools'
import { AndroidToolInvoker, BROKER_RESULT_SCHEMA, compactUiTree, modelFacingResult, renderBrokerResult, type InvokerConfig } from './invoker.js'
import { AndroidOfflineError } from './link.js'
import { PROTOCOL, type JsonObject, type WireFrame } from './wire.js'

const RETRYABLE_FAILURE: JsonObject = {
  status: 'failed',
  error: { code: 'PROVIDER_TIMEOUT', message: 'provider timed out', retryable: true },
}

const SUCCESS: JsonObject = { status: 'success', data: { value: 1 } }

describe('model-facing AppFunction envelopes', () => {
  it.each([false, true])('decodes JSON once without changing the raw receipt or business arrays (array=%s)', array => {
    const payload = { items: [{ id: 'one', amount: 375, names: ['one passenger'] }], description: 'quoted "text"' }
    const encoded = JSON.stringify(payload)
    const original = { status: 'success', data: { result_json: array ? [encoded] : encoded, total: [1] } }
    expect(modelFacingResult(original)).toEqual({ status: 'success', data: { result_json: payload, total: [1] } })
    expect(original.data.result_json).toEqual(array ? [encoded] : encoded)
    expect(JSON.stringify(modelFacingResult(original)).length).toBeLessThan(JSON.stringify(original).length)
  })

  it.each(['not json', 'null', 'false', '42', '"plain text"', '{"id":9007199254740993}', '{"value":1e309}', ['{}', '{}'], { nested: '{}' }])('preserves non-envelope or ambiguous values: %j', result_json => {
    const value = { status: 'success', data: { result_json } }
    expect(modelFacingResult(value)).toEqual(value)
  })
})

function makeExec(signal: AbortSignal = new AbortController().signal): ToolRunContext {
  return {
    agent: { id: 'session-1' } as unknown as Agent,
    callId: 'call-1',
    signal,
  } as unknown as ToolRunContext
}

function resultFrame(result: JsonObject): WireFrame {
  return {
    protocol: PROTOCOL,
    message_id: 'msg-1',
    connection_id: 'conn-1',
    seq: 1,
    type: 'tool.result',
    body: { session_id: 'session-1', call_id: 'call-1', result },
    auth: '',
  }
}

interface InvokerHarness {
  readonly invoker: AndroidToolInvoker
  readonly requests: JsonObject[]
}

function createInvoker(steps: Array<() => Promise<WireFrame>>, config: InvokerConfig = {}): InvokerHarness {
  const ctx = new Context()
  const requests: JsonObject[] = []
  ctx.provide('osSessions', { owns: () => true })
  ctx.provide('attachments', { saveImage: async () => ({
    attachmentId: 'saved-capture', mediaType: 'image/jpeg', bytes: 4, width: 1, height: 1,
  }) })
  ctx.provide('osAndroid', {
    request: async (_type: string, body: JsonObject) => {
      requests.push(body)
      const step = steps.shift()
      if (step === undefined) throw new Error('unexpected extra device call')
      return await step()
    },
    send: async () => 'message-id',
  })
  return { invoker: new AndroidToolInvoker(ctx, config), requests }
}

describe('invoker retry-once', () => {
  afterEach(() => vi.useRealTimers())

  it('retries a retryable failure once and returns the second success', async () => {
    const harness = createInvoker([
      async () => resultFrame(RETRYABLE_FAILURE),
      async () => resultFrame(SUCCESS),
    ])
    const result = await harness.invoker.invoke('gui.click', {}, makeExec())
    expect(harness.requests).toHaveLength(2)
    expect(result.status).toBe('success')
  })

  it('returns the second failure with an [auto-retried once] prefix when the retry also fails', async () => {
    const harness = createInvoker([
      async () => resultFrame(RETRYABLE_FAILURE),
      async () => resultFrame({ status: 'failed', error: { code: 'STILL_DOWN', message: 'still down', retryable: true } }),
    ])
    const result = await harness.invoker.invoke('gui.click', {}, makeExec())
    expect(harness.requests).toHaveLength(2)
    expect(result.status).toBe('failed')
    const error = result.error as JsonObject
    expect(error.code).toBe('STILL_DOWN')
    expect(error.message).toBe('[auto-retried once] still down')
  })

  it('does not retry a non-retryable failure', async () => {
    const harness = createInvoker([
      async () => resultFrame({ status: 'denied', error: { code: 'DENIED', message: 'policy denied', retryable: false } }),
    ])
    const result = await harness.invoker.invoke('gui.click', {}, makeExec())
    expect(harness.requests).toHaveLength(1)
    expect((result.error as JsonObject).message).toBe('policy denied')
  })

  it.each([
    ['not_found', 'SELECTOR_NO_MATCH'],
    ['ambiguous', 'AMBIGUOUS_SELECTOR'],
  ])('preserves the Android %s selector failure through tool output validation', async (status, code) => {
    const failure: JsonObject = {
      status,
      error: { code, message: 'Revise the current UI selector', retryable: false },
      backend: 'OS_NATIVE_GUI',
    }
    const harness = createInvoker([async () => resultFrame(failure)])
    const result = await harness.invoker.invoke('gui.click', { text: 'A control' }, makeExec())
    expect(harness.requests).toHaveLength(1)
    expect(result).toEqual(failure)
    expect(validateJsonSchemaValue(BROKER_RESULT_SCHEMA, result, 'value')).toEqual([])
  })

  it.each([true, false])('refreshes a stale screen without repeating its click (adapter retryable=%s)', async (retryable) => {
    const harness = createInvoker([
      async () => resultFrame({ status: 'stale_observation', error: { code: 'STALE_UI', message: 'old node', retryable } }),
      async () => ({ ...resultFrame({ status: 'success', data: { package: 'payment', nodes: [{ node_handle: 'node_99' }] } }),
        body: { session_id: 'session-1', call_id: 'call-1:observe', result: { status: 'success', data: { package: 'payment', nodes: [{ node_handle: 'node_99' }] } } } }),
    ])
    const result = await harness.invoker.invoke('gui.click', { node_handle: 'node_1', expected_package: 'hotel' }, makeExec())
    expect(harness.requests.map(r => r.capability_id)).toEqual(['gui.click', 'gui.observe'])
    expect(harness.requests[1]?.arguments).toEqual({ include_tree: true, screenshot: 'none' })
    expect(result.status).toBe('stale_observation')
    expect((result.error as JsonObject).retryable).toBe(false)
    expect((result.data as JsonObject).recovery_observation).toEqual({ status: 'success', data: { package: 'payment', nodes: [{ node_handle: 'node_99' }] } })
  })

  it('keeps the original GUI failure if the read-only recovery loses its connection', async () => {
    const harness = createInvoker([
      async () => resultFrame({ status: 'failed', error: { code: 'SCROLL_REJECTED', message: 'rejected', retryable: false } }),
      async () => { throw new AndroidOfflineError() },
    ])
    const result = await harness.invoker.invoke('gui.scroll', {}, makeExec())
    expect(harness.requests.map(r => r.capability_id)).toEqual(['gui.scroll', 'gui.observe'])
    expect((result.error as JsonObject).code).toBe('SCROLL_REJECTED')
    expect(((result.data as JsonObject).recovery_observation as JsonObject).status).not.toBe('success')
  })

  it('does not start GUI recovery after cancellation', async () => {
    const controller = new AbortController()
    const harness = createInvoker([async () => {
      controller.abort()
      return resultFrame({ status: 'stale_observation', error: { code: 'STALE_UI', message: 'old node', retryable: true } })
    }])
    const result = await harness.invoker.invoke('gui.click', {}, makeExec(controller.signal))
    expect(harness.requests).toHaveLength(1)
    expect((result.error as JsonObject).retryable).toBe(false)
  })

  it('does not retry when retryOnce is disabled', async () => {
    const harness = createInvoker([async () => resultFrame(RETRYABLE_FAILURE)], { retryOnce: false })
    const result = await harness.invoker.invoke('gui.click', {}, makeExec())
    expect(harness.requests).toHaveLength(1)
    expect((result.error as JsonObject).message).toBe('provider timed out')
  })

  it('waits one second before retrying ANDROID_OFFLINE, then succeeds', async () => {
    vi.useFakeTimers()
    let calls = 0
    const harness = createInvoker([
      async () => {
        calls += 1
        throw new AndroidOfflineError()
      },
      async () => {
        calls += 1
        return resultFrame(SUCCESS)
      },
    ])
    const pending = harness.invoker.invoke('gui.click', {}, makeExec())
    await vi.advanceTimersByTimeAsync(500)
    expect(calls).toBe(1)
    await vi.advanceTimersByTimeAsync(600)
    const result = await pending
    expect(calls).toBe(2)
    expect(result.status).toBe('success')
  })

  it('does not retry after the execution is aborted', async () => {
    const controller = new AbortController()
    const harness = createInvoker([async () => resultFrame(RETRYABLE_FAILURE)])
    controller.abort()
    const result = await harness.invoker.invoke('gui.click', {}, makeExec(controller.signal))
    expect(harness.requests).toHaveLength(1)
    expect((result.error as JsonObject).message).toBe('provider timed out')
  })
})

describe('text observation invocations', () => {
  afterEach(() => vi.unstubAllEnvs())

  it.each(['gui.screenshot', 'gui.screenshot.node', 'gui.screenshot.region'])('blocks %s before contacting Android', async capability => {
    vi.stubEnv('OSA_OBSERVATION_MODE', 'text')
    vi.stubEnv('OSA_MODEL_INPUT', 'text')
    const harness = createInvoker([])
    const result = await harness.invoker.invoke(capability, {}, makeExec())
    expect(result.status).toBe('unavailable')
    expect(harness.requests).toHaveLength(0)
  })

  it.each([
    ['gui.observe', { screenshot: 'required' }, { screenshot: 'none' }],
    ['gui.click', { node_handle: 'node', observe_screenshot: true }, { node_handle: 'node', observe_screenshot: false }],
    ['gui.tree', { max_nodes: 100 }, { max_nodes: 100 }],
  ])('preserves text operations and disables screenshots for %s', async (capability, args, expected) => {
    vi.stubEnv('OSA_OBSERVATION_MODE', 'text')
    vi.stubEnv('OSA_MODEL_INPUT', 'text')
    const harness = createInvoker([async () => resultFrame({ status: 'success', data: {
      tree: { text: 'current button' }, _osa_image: { data_base64: 'not-to-be-loaded' },
    } })])
    const result = await harness.invoker.invoke(capability, args, makeExec())
    expect(harness.requests[0]?.arguments).toEqual(expected)
    expect(result).toEqual({ status: 'success', data: { tree: { text: 'current button' }, image_input_disabled: true } })
  })
})

describe('hybrid observation compatibility', () => {
  afterEach(() => vi.unstubAllEnvs())
  const bytes = Buffer.from([0xff, 0xd8, 0xff, 0xd9])
  const imageResult = () => resultFrame({ status: 'success', data: {
    tree: { text: 'button' }, _osa_image: {
      media_type: 'image/jpeg', data_base64: bytes.toString('base64'),
      sha256: createHash('sha256').update(bytes).digest('hex'),
    },
  } })

  it.each([undefined, 'hybrid'])('keeps explicitly requested screenshots and their images for mode %s', async mode => {
    vi.stubEnv('OSA_OBSERVATION_MODE', mode)
    vi.stubEnv('OSA_MODEL_INPUT', undefined)
    for (const [capability, args] of [['gui.observe', { screenshot: 'auto' }], ['gui.click', { observe_screenshot: true }], ['gui.screenshot', {}]] as const) {
      const harness = createInvoker([async () => imageResult()])
      const result = await harness.invoker.invoke(capability, { ...args }, makeExec())
      expect(harness.requests[0]?.arguments).toEqual(args)
      expect(result.status).toBe('success')
      expect(renderBrokerResult(result).map(block => block.type)).toEqual(['text', 'image'])
      expect(result.data).toMatchObject({ tree: { text: 'button' } })
    }
  })

  it('loads screenshots on demand: GUI actions and observations default to the tree only', async () => {
    vi.stubEnv('OSA_OBSERVATION_MODE', 'hybrid')
    vi.stubEnv('OSA_MODEL_INPUT', undefined)
    for (const [capability, expected] of [['gui.observe', { screenshot: 'none' }], ['gui.click', { observe_screenshot: false }],
      ['gui.scroll', { observe_screenshot: false }]] as const) {
      const harness = createInvoker([async () => resultFrame({ status: 'success', data: {} })])
      await harness.invoker.invoke(capability, {}, makeExec())
      expect(harness.requests[0]?.arguments).toEqual(expected)
    }
  })
})

describe('compact UI tree', () => {
  const nodes = [
    { node_handle: 'node_1', role: 'text', clickable: false, editable: false, enabled: true, checkable: false, checked: false, selected: false, bounds: [0, 0, 1080, 2400], resource_id: 'android:id/content' },
    { node_handle: 'node_2', role: 'button', clickable: true, editable: false, enabled: true, checkable: false, checked: false, selected: false, bounds: [17, 85, 143, 211], text: 'Pay', parent_handle: 'node_1' },
    { node_handle: 'node_3', role: 'checkbox', clickable: true, editable: false, enabled: false, checkable: true, checked: true, selected: false, bounds: [1, 2, 3, 4], description: 'Window seat', parent_handle: 'node_1', hint: 'seat' },
    { node_handle: 'node_4', role: 'scroll_container', clickable: false, editable: false, enabled: true, checkable: false, checked: false, selected: false, bounds: [0, 0, 9, 9], scrollable: true, available_scroll_directions: ['down'], parent_handle: 'node_1' },
  ]

  it('writes one line per control with only true flags and exact handles', () => {
    expect(compactUiTree(nodes).split('\n')).toEqual([
      'node_1 text id=content @0,0,1080,2400',
      'node_2 button [click] "Pay" @17,85,143,211 ^node_1',
      'node_3 checkbox [click,checked,disabled] desc="Window seat" @1,2,3,4 ^node_1 hint="seat"',
      'node_4 scroll_container [scroll] @0,0,9,9 ^node_1 scroll=down',
    ])
  })

  it('renders observations and recovery observations compactly without changing the stored result', () => {
    const value = { status: 'success', data: { package: 'p', content_trust: 'untrusted_app_observation', nodes,
      recovery_observation: { status: 'success', data: { package: 'p', nodes } } } }
    const text = (renderBrokerResult(value as never)[0] as { text: string }).text
    const rendered = JSON.parse(text)
    expect(rendered.data.nodes).toBeUndefined()
    expect(rendered.data.ui_tree).toContain('node_2 button [click] "Pay"')
    expect(rendered.data.recovery_observation.data.ui_tree).toContain('node_4 scroll_container')
    expect(value.data.nodes).toHaveLength(4)
    expect(text.length).toBeLessThan(JSON.stringify(value).length / 2)
  })
})

describe('workspace task monitor cleanup', () => {
  it('uses the recorded subscription address without restoring or impersonating another Agent', async () => {
    const ctx = new Context()
    const forget = vi.fn()
    let needed = false
    ctx.provide('osSessions', { owns: (agent: Agent) => agent.id === 'session-1' })
    ctx.provide('osTasks', { activation: {
      closedTaskMonitors: (id: string) => id === 'closed-task' && !needed
        ? [{ monitor_id: 'watch-1', session_id: 'original-session' }] : [], forget,
    } })
    const request = vi.fn(async (_type: string, body: JsonObject) => ({ ...resultFrame(SUCCESS), body: {
      session_id: body.session_id, call_id: body.call_id, result: { status: 'success', data: { removed: true } },
    } }))
    ctx.provide('osAndroid', { request, send: vi.fn() })
    const invoker = new AndroidToolInvoker(ctx, {})
    expect(await invoker.removeTaskMonitor('closed-task', 'watch-1', makeExec())).toMatchObject({ status: 'success' })
    expect(request.mock.calls[0]![1]).toMatchObject({ session_id: 'original-session', capability_id: 'os.monitor.remove', arguments: { monitor_id: 'watch-1' } })
    expect(forget).toHaveBeenCalledWith('original-session', 'watch-1')
    needed = true
    expect(await invoker.removeTaskMonitor('closed-task', 'watch-1', makeExec())).toMatchObject({ error: { code: 'MONITOR_STILL_REQUIRED' } })
    expect(await invoker.removeTaskMonitor('unrelated-task', 'watch-1', makeExec())).toMatchObject({ error: { code: 'MONITOR_STILL_REQUIRED' } })
    expect(request).toHaveBeenCalledTimes(1)
  })
})

describe('broker image rendering', () => {
  it('renders attachment-store PNG normalization as a model image block', () => {
    const blocks = renderBrokerResult({
      status: 'success',
      data: {
        image_attachments: [{
          attachmentId: 'sha256:abc',
          mediaType: 'image/png',
          bytes: 5_587,
          width: 115,
          height: 256,
          name: 'android-call-0.jpg',
        }],
      },
    })
    expect(blocks.map(block => block.type)).toEqual(['text', 'image'])
  })
})
