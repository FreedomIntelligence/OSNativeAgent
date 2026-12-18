// Exercise the installed adapter, provider configuration and DSH retry executor
// using a local HTTP server. The test intervals are scaled down; no cloud calls.
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { createRequire } from 'node:module'
import { dirname, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const runtimeRoot = resolve(process.argv[2] ?? resolve(dirname(fileURLToPath(import.meta.url)), '..'))
const require = createRequire(resolve(runtimeRoot, 'package.json'))
const baseRequire = createRequire(require.resolve('@deepseek-ai/dsh-base'))
const { Context } = await import(pathToFileURL(require.resolve('@deepseek-ai/cordis')).href)
const { Config, apply } = await import(pathToFileURL(baseRequire.resolve('@deepseek-ai/dsh-llm-pi-ai')).href)
const { apply: applyRetry } = await import(pathToFileURL(baseRequire.resolve('@deepseek-ai/dsh-llm-retry')).href)
const { ModelRecoveryService } = await import(pathToFileURL(resolve(runtimeRoot, 'dsh-osnative/lib/model-recovery.js')).href)
const requests = []
const agents = new Map()
const schedule = [100, 200, 300, 400, 500]
const provider = 'osnative-model'
let closedRequests = 0
const server = createServer(async (req, res) => {
  const chunks = []
  for await (const chunk of req) chunks.push(chunk)
  const body = JSON.parse(Buffer.concat(chunks).toString('utf8'))
  const mode = body.messages.at(-1).content
  requests.push({ mode, body })
  const timers = []
  res.on('close', () => { closedRequests++; timers.forEach(clearTimeout) })
  const delta = text => res.write(`data: ${JSON.stringify({ id: 'local-timeout-check', object: 'chat.completion.chunk', created: 1, model: 'test-model', choices: [{ index: 0, delta: { content: text }, finish_reason: null }] })}\n\n`)
  const finish = () => {
    res.write(`data: ${JSON.stringify({ id: 'local-timeout-check', object: 'chat.completion.chunk', created: 1, model: 'test-model', choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } })}\n\n`)
    res.end('data: [DONE]\n\n')
  }
  if (mode === 'hang') return
  res.writeHead(200, { 'Content-Type': 'text/event-stream' })
  res.flushHeaders()
  if (mode === 'empty-recover' && requests.filter(r => r.mode === mode).length < 7) {
    finish()
    return
  }
  if (mode === 'server-recover' && requests.filter(r => r.mode === mode).length < 3) {
    res.end(`data: ${JSON.stringify({ error: { message: 'Stream interrupted (OpenAIServerError). Please retry.', type: 'server_error' } })}\n\n`)
    return
  }
  if (mode === 'filter-always'
      || mode === 'filter-recover' && requests.filter(r => r.mode === mode).length < 3
      || mode === 'filter-delayed-recover' && requests.filter(r => r.mode === mode).length < 8) {
    res.write(`data: ${JSON.stringify({ id: 'local-filter-check', object: 'chat.completion.chunk', created: 1, model: 'test-model', choices: [{ index: 0, delta: { content: '' }, finish_reason: 'content_filter' }] })}\n\n`)
    res.write(`data: ${JSON.stringify({ id: 'local-filter-check', object: 'chat.completion.chunk', created: 1, model: 'test-model', choices: [], usage: { prompt_tokens: 5, completion_tokens: 1, total_tokens: 6 } })}\n\n`)
    res.end('data: [DONE]\n\n')
    return
  }
  if (mode === 'heartbeat') {
    for (let i = 0; i < 20; i++) timers.push(setTimeout(() => res.write(': keepalive\n\n'), i * 20))
  } else if (mode === 'stream') {
    for (let i = 0; i < 8; i++) timers.push(setTimeout(() => delta('x'), i * 40))
    timers.push(setTimeout(finish, 320))
  } else if (mode !== 'recover' || requests.filter(r => r.mode === mode).length >= 3) {
    delta('ok')
    finish()
  }
})
await new Promise(done => server.listen(0, '127.0.0.1', done))
const ctx = new Context()
let adapter
ctx.provide('agents', { get: id => agents.get(id) })
ctx.provide('credentials', { resolve: async () => ({ value: 'local-test-placeholder' }) })
ctx.provide('llm', {
  registerConfigurableProviders: () => ({ replace() {} }),
  registerModelDiscovery() {},
  registerAdapter: (_routes, value) => { adapter = value; return { replace() {} } },
})
const profile = {
  apiKeyEnv: 'OSNATIVE_LOCAL_TEST_KEY', api: 'openai-completions',
  baseURL: `http://127.0.0.1:${server.address().port}/v1`,
  timeoutMs: 800, streamIdleTimeoutMs: 800, requestTimeoutsMs: schedule,
  retryPolicy: { mode: 'normal', maxRetries: 4, retryableCodes: ['TIMEOUT', 'SERVER', 'EMPTY_RESPONSE', 'CONTENT_FILTER'], backoff: { initialDelayMs: 1, maxDelayMs: 1, jitterRatio: 0 } },
  models: [{ id: 'test-model', input: ['text'], reasoningEfforts: { low: 'low' } }],
}
let recover
applyRetry({
  on: (name, listener) => { assert.equal(name, 'agent/request-error'); recover = listener; return () => {} },
  effect() {}, logger: { warn() {} },
}, {}, { random: () => 0.5 })
function session(id) {
  const value = { id, session: { events: [], append(type, data) { this.events.push({ type, data }) } } }
  agents.set(id, value)
  return value
}
function nextStep(agent, turn, step) { agent.session.append('step/start', { turn, step }) }
function options(id, mode, signal) {
  return { provider, model: 'test-model', temperature: 1, reasoningEffort: 'low',
    ...(id === undefined ? {} : { sessionId: id }), signal,
    messages: [{ role: 'user', content: [{ type: 'text', text: mode }] }] }
}
async function attempt(id, mode, signal = AbortSignal.timeout(5000)) {
  const chunks = []
  try {
    for await (const chunk of adapter.stream(options(id, mode, signal))) chunks.push(chunk)
    const error = chunks.find(c => c.type === 'finish' && ['error', 'aborted'].includes(c.reason.kind))
    return error ? { failure: error.reason.failure } : { chunks }
  } catch (error) { return { failure: { code: error.code, message: error.message } } }
}
async function runStep(id, mode, turn, step, recoverRequest = recover) {
  const agent = agents.get(id)
  nextStep(agent, turn, step)
  const failures = []
  const signal = AbortSignal.timeout(10000)
  while (true) {
    const result = await attempt(id, mode, signal)
    if (!result.failure) return { failures, result }
    failures.push(result.failure)
    const action = await recoverRequest({ agent, turn, step, provider, failure: result.failure,
      retryPolicy: adapter.providerRetryPolicy(provider), signal }, async () => undefined)
    if (action?.kind !== 'retry') return { failures, result }
  }
}
try {
  apply(ctx, Config({ providers: { [provider]: profile } }))
  assert(adapter)
  session('main')
  const failed = await runStep('main', 'hang', 1, 1)
  assert.deepEqual(failed.failures.map(f => f.message), schedule.map(ms => `pi-ai stream idle timeout after ${ms}ms`))
  assert.equal(requests.length, 5, 'exactly five attempts, including the initial request')
  assert.equal(agents.get('main').session.events.filter(e => e.type === 'llm/retry').length, 4)
  const recovered = await runStep('main', 'recover', 1, 2)
  assert.equal(recovered.failures.length, 2)
  assert.equal(recovered.result.failure, undefined)
  assert.deepEqual(recovered.failures.map(f => f.message), schedule.slice(0, 2).map(ms => `pi-ai stream idle timeout after ${ms}ms`))
  session('server-recovery')
  const serverRecovered = await runStep('server-recovery', 'server-recover', 1, 1)
  assert.deepEqual(serverRecovered.failures.map(f => f.code), ['SERVER', 'SERVER'])
  assert.equal(serverRecovered.result.failure, undefined)
  assert.equal(requests.filter(r => r.mode === 'server-recover').length, 3)
  session('filter-recovery')
  const filterRecovered = await runStep('filter-recovery', 'filter-recover', 1, 1)
  assert.deepEqual(filterRecovered.failures.map(f => f.code), ['CONTENT_FILTER', 'CONTENT_FILTER'])
  assert.equal(filterRecovered.result.failure, undefined)
  assert.equal(requests.filter(r => r.mode === 'filter-recover').length, 3)
  session('filter-exhaustion')
  const filterExhausted = await runStep('filter-exhaustion', 'filter-always', 1, 1)
  assert.deepEqual(filterExhausted.failures.map(f => f.code), Array(5).fill('CONTENT_FILTER'))
  assert.equal(requests.filter(r => r.mode === 'filter-always').length, 5, 'content_filter uses the configured normal retry budget')
  const recoveryContext = new Context()
  recoveryContext.provide('sessions', { flush: async () => undefined })
  applyRetry(recoveryContext, {}, { random: () => 0.5 })
  const recovery = new ModelRecoveryService(recoveryContext, 10)
  try {
    const resumed = session('empty-recovery')
    const result = await runStep('empty-recovery', 'empty-recover', 1, 1,
      (payload, next) => recoveryContext.waterfall('agent/request-error', payload, next))
    assert.equal(result.result.failure, undefined)
    assert.deepEqual(result.failures.map(f => f.code), Array(6).fill('EMPTY_RESPONSE'))
    assert.equal(resumed.session.events.filter(e => e.type === 'step/start').length, 1)
    assert.equal(resumed.session.events.filter(e => e.type === 'llm/retry').length, 4)
    assert.equal(resumed.session.events.filter(e => e.type === 'llm/recovery-wait').length, 2)
    assert.equal(resumed.session.events.filter(e => e.type === 'llm/recovery-started').length, 2)
    const bodies = requests.filter(r => r.mode === 'empty-recover').map(r => JSON.stringify(r.body))
    assert.equal(bodies.length, 7)
    assert.equal(new Set(bodies).size, 1, 'normal and delayed recovery must send identical request bodies')
    assert.equal(recovery.status().pending.length, 0)
    const filterAgent = session('filter-delayed-recovery')
    const filterResult = await runStep('filter-delayed-recovery', 'filter-delayed-recover', 1, 1,
      (payload, next) => recoveryContext.waterfall('agent/request-error', payload, next))
    assert.equal(filterResult.result.failure, undefined)
    assert.deepEqual(filterResult.failures.map(f => f.code), Array(7).fill('CONTENT_FILTER'))
    assert.equal(filterAgent.session.events.filter(e => e.type === 'step/start').length, 1)
    assert.equal(filterAgent.session.events.filter(e => e.type === 'llm/retry').length, 4)
    assert.equal(filterAgent.session.events.filter(e => e.type === 'llm/recovery-wait').length, 3)
    assert.equal(filterAgent.session.events.filter(e => e.type === 'llm/recovery-started').length, 3)
    const filterBodies = requests.filter(r => r.mode === 'filter-delayed-recover').map(r => JSON.stringify(r.body))
    assert.equal(filterBodies.length, 8)
    assert.equal(new Set(filterBodies).size, 1, 'content_filter retries preserve the exact request across normal and delayed recovery')
    assert.equal(recovery.status().pending.length, 0)
  } finally { await recovery.dispose() }
  nextStep(agents.get('main'), 1, 3)
  const streaming = await attempt('main', 'stream')
  assert.equal(streaming.failure, undefined, 'usable output keeps an active stream alive beyond the idle bound')
  assert(streaming.chunks.some(c => c.type === 'finish'))
  nextStep(agents.get('main'), 1, 4)
  assert.equal((await attempt('main', 'heartbeat')).failure.message, 'pi-ai stream idle timeout after 100ms')
  const aborted = await attempt('main', 'hang', AbortSignal.timeout(30))
  assert.equal(aborted.failure.code, 'ABORTED')
  assert.equal(await recover({ agent: agents.get('main'), turn: 1, step: 4, provider,
    failure: aborted.failure, retryPolicy: adapter.providerRetryPolicy(provider), signal: new AbortController().signal }, async () => undefined), undefined)
  assert.equal((await attempt(undefined, 'hang')).failure.message, 'pi-ai stream idle timeout after 800ms', 'auxiliary calls retain their existing bounds')
  const other = session('other')
  nextStep(other, 2, 1)
  other.session.append('llm/retry', { turn: 2, step: 1, provider, retry: 2 })
  const independent = await Promise.all([attempt('main', 'hang'), attempt('other', 'hang')])
  assert.deepEqual(independent.map(r => r.failure.message), [100, 300].map(ms => `pi-ai stream idle timeout after ${ms}ms`))
  nextStep(other, 3, 1)
  assert.equal((await attempt('other', 'hang')).failure.message, 'pi-ai stream idle timeout after 100ms', 'new turns reset attempts too')
  for (const invalid of [[], [0], [100, -1], [100, Infinity], [100, 200]]) {
    assert.throws(() => apply(ctx, { providers: { [provider]: { ...profile, requestTimeoutsMs: invalid } } }))
  }
  for (const { body } of requests) {
    assert.equal(body.model, 'test-model')
    assert.equal(body.temperature, 1)
    assert.equal(body.reasoning_effort, 'low')
    for (const field of ['max_tokens', 'max_completion_tokens', 'max_output_tokens', 'maxTokens']) assert.equal(Object.hasOwn(body, field), false)
  }
  await new Promise(done => setTimeout(done, 30))
  assert.equal(closedRequests, requests.length, 'timed-out and cancelled HTTP attempts must be closed')
  console.log(JSON.stringify({ verified: true, model_calls: 0, local_http_requests: requests.length,
    cases: ['five_attempts', 'recovery', 'named_server_error_recovery', 'content_filter_recovery', 'content_filter_retry_budget', 'content_filter_delayed_recovery', 'post_limit_same_step_recovery', 'identical_recovery_payloads', 'step_reset', 'turn_reset', 'active_stream', 'heartbeat_timeout', 'caller_abort', 'auxiliary_bounds', 'session_isolation', 'invalid_config', 'output_caps_unset', 'http_cleanup'] }))
} finally {
  server.closeAllConnections()
  await new Promise(done => server.close(done))
}
