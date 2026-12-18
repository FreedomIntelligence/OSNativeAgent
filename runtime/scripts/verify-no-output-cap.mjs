// Exercise the installed DSH adapter and pi-ai serializer against a local HTTP
// receiver. No credentials, model service, Android state or token usage needed.
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { createRequire } from 'node:module'
import { dirname, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const runtimeRoot = resolve(process.argv[2] ?? resolve(dirname(fileURLToPath(import.meta.url)), '..'))
const require = createRequire(resolve(runtimeRoot, 'package.json'))
const baseRequire = createRequire(require.resolve('@deepseek-ai/dsh-base'))
const adapterPath = baseRequire.resolve('@deepseek-ai/dsh-llm-pi-ai')
const { PiAiAdapter } = await import(pathToFileURL(adapterPath).href)
// pi-ai publishes ESM-only exports; load the installed peer beside the adapter.
const piRoot = resolve(dirname(adapterPath), '../../../@earendil-works/pi-ai/dist')
const { createProvider } = await import(pathToFileURL(resolve(piRoot, 'index.js')).href)
const { openAICompletionsApi } = await import(pathToFileURL(resolve(piRoot, 'api/openai-completions.lazy.js')).href)
const { openAIResponsesApi } = await import(pathToFileURL(resolve(piRoot, 'api/openai-responses.lazy.js')).href)
const originalCap = process.env.OSA_MODEL_MAX_OUTPUT_TOKENS
const requests = []
const requestBudgets = []
const accountingRows = []
const { ModelAccounting } = await import(pathToFileURL(resolve(runtimeRoot, 'dsh-osnative/lib/model-accounting.js')).href)
const accounting = new ModelAccounting(row => accountingRows.push(row))
const receiver = createServer(async (req, res) => {
  const chunks = []
  for await (const chunk of req) chunks.push(chunk)
  requests.push(JSON.parse(Buffer.concat(chunks).toString('utf8')))
  res.writeHead(200, { 'Content-Type': 'text/event-stream', 'x-request-id': `local-http-${requests.length}` })
  if (req.url.endsWith('/responses')) {
    const item = { type: 'message', id: 'msg_local', role: 'assistant', status: 'completed',
      content: [{ type: 'output_text', text: 'local verification ok', annotations: [] }] }
    for (const event of [
      { type: 'response.output_item.added', output_index: 0, item: { ...item, content: [] } },
      { type: 'response.content_part.added', output_index: 0, content_index: 0, part: { type: 'output_text', text: '', annotations: [] } },
      { type: 'response.output_text.delta', output_index: 0, content_index: 0, delta: 'local verification ok' },
      { type: 'response.output_item.done', output_index: 0, item },
      { type: 'response.completed', response: { id: 'resp_local', status: 'completed', model: 'test-model',
        output: [item], usage: { input_tokens: 1, output_tokens: 1, total_tokens: 2 } } },
    ]) res.write(`data: ${JSON.stringify(event)}\n\n`)
    res.end()
    return
  }
  for (const delta of [
    { choices: [{ index: 0, delta: { role: 'assistant', content: 'local verification ok' }, finish_reason: null }] },
    { choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } },
  ]) res.write(`data: ${JSON.stringify({ id: 'local-verification', object: 'chat.completion.chunk', created: 1, model: 'test-model', ...delta })}\n\n`)
  res.end('data: [DONE]\n\n')
})
await new Promise(done => receiver.listen(0, '127.0.0.1', done))
try {
  const received = []
  for (const cap of [undefined, '16384']) {
    if (cap === undefined) delete process.env.OSA_MODEL_MAX_OUTPUT_TOKENS
    else process.env.OSA_MODEL_MAX_OUTPUT_TOKENS = cap
  for (const [api, apiFactory] of [['openai-completions', openAICompletionsApi], ['openai-responses', openAIResponsesApi]]) {
    const provider = 'osnative-model'
    const model = {
      id: 'test-model', name: 'Local serializer verification', provider,
      api, baseUrl: `http://127.0.0.1:${receiver.address().port}/v1`,
      reasoning: true, thinkingLevelMap: { low: 'low' }, input: ['text'], contextWindow: 128000, maxTokens: 32768,
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    }
    const profiles = new Map([[provider, {
      provider, configuredMaxTokens: new Map(), streamIdleTimeoutMs: 10000,
      piProvider: createProvider({
        id: provider, name: provider, models: [model], api: apiFactory(),
        auth: { apiKey: { name: 'local test', resolve: async () => ({ auth: { apiKey: 'local-test-placeholder' }, source: 'local test' }) } },
      }),
    }]])
    const adapter = new PiAiAdapter({ profiles: () => profiles, resolveApiKey: async () => 'local-test-placeholder' })
    // The last case reproduces the upstream compaction call's internal option;
    // it must also disappear from the actual HTTP body.
    for (const supplied of [{ sessionId: 'main-verification' }, {}, { maxTokens: 8192 }]) {
      requestBudgets.push(cap === undefined ? undefined : Number(cap))
      const call = {
        provider, model: model.id, reasoningEffort: 'low', temperature: 1,
        ...supplied,
        messages: [{ role: 'user', content: [{ type: 'text', text: 'local serializer check' }] }],
        signal: AbortSignal.timeout(10000),
      }
      for await (const _ of accounting.observe(call, () => adapter.stream(call))) received.push(_)
    }
  }
  }
  assert.equal(requests.length, 12, `Expected local HTTP requests; adapter returned ${JSON.stringify(received)}`)
  assert.equal(accountingRows.filter(row => row.event === 'http_started').length, requests.length)
  assert.equal(accountingRows.filter(row => row.event === 'http_headers' && row.http_status === 200).length, requests.length)
  assert.equal(accountingRows.filter(row => row.event === 'model_call_finished' && row.http_attempts === 1).length, requests.length)
  // The installed adapter omits optional zero cache buckets. Valid required
  // input/output counters remain usable without these optional fields.
  assert.equal(accountingRows.filter(row => row.event === 'model_call_finished'
    && row.usage?.inputTokens === 1 && row.usage?.outputTokens === 1 && row.usage_evidence.complete).length, requests.length)
  assert.equal(accountingRows.some(row => row.provider_request_ids?.['x-request-id'] === 'local-http-6'), true)
  assert.equal(JSON.stringify(accountingRows).includes('local-test-placeholder'), false)
  assert.equal(received.filter(chunk => chunk.type === 'finish' && chunk.reason.kind === 'error').length, 0)
  for (const [index, body] of requests.entries()) {
    assert.equal(body.model, 'test-model')
    assert.equal(body.temperature, 1)
    assert.equal(body.reasoning?.effort ?? body.reasoning_effort, 'low')
    const capFields = ['max_tokens', 'max_completion_tokens', 'max_output_tokens', 'maxTokens'].filter(field => Object.hasOwn(body, field))
    if (requestBudgets[index] === undefined) {
      assert.deepEqual(capFields, [], 'Default requests must omit an output cap')
    } else {
      assert.equal(capFields.length, 1, 'A request must carry exactly one output-budget field')
      assert.equal(body[capFields[0]], requestBudgets[index], 'Main, auxiliary and compaction requests must use the exact selected budget')
      if (body.input !== undefined) assert.equal(capFields[0], 'max_output_tokens')
    }
  }
  console.log(JSON.stringify({ verified: true, scope: 'installed DSH adapter HTTP payload and request/usage accounting: Chat Completions and Responses; main, auxiliary, upstream compaction option', requests: requests.length, accounted_http_attempts: requests.length, default_output_cap_fields: [], explicit_output_budget: 16384, capped_requests: requestBudgets.filter(value => value !== undefined).length }))
} finally {
  if (originalCap === undefined) delete process.env.OSA_MODEL_MAX_OUTPUT_TOKENS
  else process.env.OSA_MODEL_MAX_OUTPUT_TOKENS = originalCap
  accounting.dispose()
  receiver.closeAllConnections()
  await new Promise(done => receiver.close(done))
}
