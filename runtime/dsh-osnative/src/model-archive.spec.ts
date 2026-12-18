import { afterEach, describe, expect, it, vi } from 'vitest'
import { createServer } from 'node:http'
import { mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { GenerateOptions, StreamChunk } from '@deepseek-ai/dsh-llm'
import { ModelArchive } from './model-archive.js'
import { ModelAccounting } from './model-accounting.js'

const roots: string[] = []
const root = () => { const path = mkdtempSync(join(tmpdir(), 'osa-training-')); roots.push(path); return path }
const options = { model: 'test', provider: 'local', sessionId: 'osa_test1234', messages: [] } as unknown as GenerateOptions
const rows = (path: string) => readFileSync(path, 'utf8').trim().split('\n').map(row => JSON.parse(row))
afterEach(() => { vi.unstubAllGlobals(); vi.useRealTimers(); for (const path of roots.splice(0)) rmSync(path, { recursive: true, force: true }) })

describe('training archive', () => {
  it('preserves actual HTTP requests, retry bodies, SSE bytes and parsed outputs without credential headers', async () => {
    const directory = root()
    const received: string[] = []
    const output = 'data: {"choices":[{"delta":{"content":"你好"}}]}\n\ndata: [DONE]\n\n'
    const server = createServer(async (request, response) => {
      const chunks = []
      for await (const chunk of request) chunks.push(chunk)
      received.push(Buffer.concat(chunks).toString())
      response.writeHead(received.length === 1 ? 429 : 200, { 'content-type': received.length === 1 ? 'application/json' : 'text/event-stream' })
      response.end(received.length === 1 ? '{"error":"retry"}' : output)
    })
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    const address = server.address() as { port: number }
    const payload = JSON.stringify({ model: 'test', messages: [
      { role: 'system', content: 'system prompt' }, { role: 'user', content: [{ type: 'image_url', image_url: { url: 'data:image/png;base64,AAAA' } }] },
      { role: 'assistant', tool_calls: [{ id: 'tool1', function: { name: 'lookup', arguments: '{}' } }] },
      { role: 'tool', tool_call_id: 'tool1', content: 'result' },
    ], tools: [{ type: 'function', function: { name: 'lookup' } }] })
    const recorder = new ModelAccounting(() => {}, new ModelArchive(directory))
    async function* stream(): AsyncIterable<StreamChunk> {
      for (let i = 0; i < 2; i++) {
        const response = await fetch(`http://127.0.0.1:${address.port}/v1/chat/completions?key=SECRET`, {
          method: 'POST', body: payload, headers: { Authorization: 'Bearer SECRET' },
        })
        expect(await response.text()).toBe(i === 0 ? '{"error":"retry"}' : output)
      }
      yield { type: 'text-delta', text: '你好' } as unknown as StreamChunk
      yield { type: 'finish', reason: { kind: 'stop' } }
    }
    try {
      for await (const _ of recorder.observe(options, stream)) { /* consume */ }
      expect(received).toEqual([payload, payload])
      const [day] = readdirSync(directory)
      expect(day).toMatch(/^\d{4}-\d{2}-\d{2}$/)
      const dayPath = join(directory, day!)
      const call = join(dayPath, readdirSync(dayPath)[0]!)
      const log = rows(join(call, 'call.jsonl'))
      expect(log.find(row => row.event === 'model_call_started').session_id).toBe('osa_test1234')
      expect(log.find(row => row.event === 'model_call_finished').http_attempts).toBe(2)
      expect(log.find(row => row.event === 'model_chunk').chunk.text).toBe('你好')
      expect(JSON.stringify(log)).not.toContain('SECRET')
      const attempts = readdirSync(call).filter(name => name !== 'call.jsonl')
      expect(attempts).toHaveLength(2)
      const responses = []
      for (const attempt of attempts) {
        const path = join(call, attempt)
        expect(readFileSync(join(path, 'request.body'), 'utf8')).toBe(payload)
        const events = rows(join(path, 'events.jsonl'))
        expect(events.at(-1).event).toBe('response_complete')
        expect(JSON.stringify(events)).not.toContain('SECRET')
        responses.push(readFileSync(join(path, 'response.body'), 'utf8'))
      }
      expect(responses.sort()).toEqual([output, '{"error":"retry"}'].sort())
    } finally { recorder.dispose(); await new Promise<void>(resolve => server.close(() => resolve())) }
  })

  it('records Request bodies and cancellation without draining the stream', async () => {
    const directory = root(), archive = new ModelArchive(directory)
    archive.record({ event: 'model_call_started', call_id: 'call' })
    const attempt = await archive.begin({ call_id: 'call', attempt_id: 'attempt' }, new Request('https://local/v1/responses', { method: 'POST', body: '{"input":"hello"}' }))
    let pulls = 0, cancelled = false
    const original = new Response(new ReadableStream({ pull(controller) { pulls++; controller.enqueue(new Uint8Array([1, 2])) }, cancel() { cancelled = true } }, { highWaterMark: 0 }))
    const wrapped = attempt!.response(original)
    expect(pulls).toBe(0)
    const reader = wrapped.body!.getReader()
    expect((await reader.read()).value).toEqual(new Uint8Array([1, 2]))
    await reader.cancel()
    expect(cancelled).toBe(true)
    expect(pulls).toBe(1)
    const path = join(directory, readdirSync(directory)[0]!, 'call', 'attempt')
    expect(readFileSync(join(path, 'request.body'), 'utf8')).toBe('{"input":"hello"}')
    expect(rows(join(path, 'events.jsonl')).at(-1).event).toBe('response_cancelled')
    expect(readFileSync(join(path, 'response.body'))).toEqual(Buffer.from([1, 2]))
  })

  it('keeps transport failures separate and does not archive unrelated fetches', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => { throw new TypeError('failure') }))
    const directory = root(), recorder = new ModelAccounting(() => {}, new ModelArchive(directory))
    async function* stream(): AsyncIterable<StreamChunk> { await fetch('https://local/v1/responses', { method: 'POST', body: '{}' }) }
    try {
      await expect((async () => { for await (const _ of recorder.observe(options, stream)) {} })()).rejects.toThrow('failure')
      const day = join(directory, readdirSync(directory)[0]!)
      const calls = readdirSync(day)
      await expect(fetch('https://unrelated')).rejects.toThrow()
      expect(readdirSync(day)).toEqual(calls)
      const call = join(day, calls[0]!), attempt = readdirSync(call).find(name => name !== 'call.jsonl')!
      expect(rows(join(call, attempt, 'events.jsonl')).at(-1).event).toBe('transport_failed')
      expect(rows(join(call, 'call.jsonl')).at(-1).stream_exhausted).toBe(false)
    } finally { recorder.dispose() }
  })

  it('keeps concurrent calls separate and retries under the call start date across midnight', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date(2026, 8, 24, 23, 59, 59))
    const directory = root(), archive = new ModelArchive(directory)
    archive.record({ event: 'model_call_started', call_id: 'first' })
    vi.setSystemTime(new Date(2026, 8, 25, 0, 0, 1))
    archive.record({ event: 'model_call_started', call_id: 'second' })
    await Promise.all(['first', 'second'].map(async call_id => {
      const attempt = await archive.begin({ call_id, attempt_id: 'retry' }, 'https://local', { method: 'POST', body: call_id })
      expect(await attempt!.response(new Response(call_id)).text()).toBe(call_id)
      archive.record({ event: 'model_call_finished', call_id })
    }))
    expect(readFileSync(join(directory, '2026-09-24/first/retry/request.body'), 'utf8')).toBe('first')
    expect(readFileSync(join(directory, '2026-09-25/second/retry/request.body'), 'utf8')).toBe('second')
  })

  it('marks body stream errors and leaves Agent behavior intact when the archive cannot be written', async () => {
    const directory = root(), archive = new ModelArchive(directory)
    archive.record({ event: 'model_call_started', call_id: 'call' })
    const attempt = await archive.begin({ call_id: 'call', attempt_id: 'broken' }, 'https://local', { body: '{}' })
    const response = attempt!.response(new Response(new ReadableStream({ pull(controller) { controller.error(new Error('stream failed')) } })))
    await expect(response.text()).rejects.toThrow('stream failed')
    const path = join(directory, readdirSync(directory)[0]!, 'call/broken/events.jsonl')
    expect(rows(path).at(-1).event).toBe('response_error')
    const blocked = join(directory, 'not-a-directory')
    writeFileSync(blocked, '')
    const warn = vi.spyOn(process.stderr, 'write').mockImplementation(() => true)
    try {
      const unavailable = new ModelArchive(blocked)
      unavailable.record({ event: 'model_call_started', call_id: 'call' })
      const failed = await unavailable.begin({ call_id: 'call', attempt_id: 'attempt' }, 'https://local', { body: '{}' })
      expect(await failed!.response(new Response('answer')).text()).toBe('answer')
      expect(warn).toHaveBeenCalledTimes(1)
    } finally { warn.mockRestore() }
  })

  it('buffers tiny stream chunks and flushes exact UTF8 bytes on completion and timed checkpoints', async () => {
    const directory = root(), archive = new ModelArchive(directory)
    archive.record({ event: 'model_call_started', call_id: 'buffered' })
    const attempt = await archive.begin({ call_id: 'buffered', attempt_id: 'attempt' }, 'https://local', { body: '{}' })
    const bytes = Buffer.from('你好🙂'.repeat(10000))
    let offset = 0
    const response = attempt!.response(new Response(new ReadableStream({
      pull(controller) {
        if (offset === bytes.length) controller.close()
        else { controller.enqueue(bytes.subarray(offset, ++offset)) }
      },
    }, { highWaterMark: 0 })))
    expect(Buffer.from(await response.arrayBuffer())).toEqual(bytes)
    const path = join(directory, readdirSync(directory)[0]!, 'buffered/attempt')
    expect(readFileSync(join(path, 'response.body'))).toEqual(bytes)
    expect(rows(join(path, 'events.jsonl')).at(-1).event).toBe('response_complete')

    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    archive.record({ event: 'model_call_started', call_id: 'checkpoint' })
    const next = await archive.begin({ call_id: 'checkpoint', attempt_id: 'attempt' }, 'https://local', { body: '{}' })
    const slow = next!.response(new Response(new ReadableStream({ pull(controller) { controller.enqueue(Buffer.from('tail')) } }, { highWaterMark: 0 })))
    const reader = slow.body!.getReader()
    await reader.read()
    await vi.advanceTimersByTimeAsync(250)
    const checkpoint = join(directory, readdirSync(directory)[0]!, 'checkpoint/attempt')
    expect(readFileSync(join(checkpoint, 'response.body'), 'utf8')).toBe('tail')
    await reader.cancel()
  })
})
