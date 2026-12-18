import { afterEach, describe, expect, it, vi } from 'vitest'
import type { GenerateOptions, StreamChunk } from '@deepseek-ai/dsh-llm'
import { ModelAccounting, usageEvidence } from './model-accounting.js'

afterEach(() => vi.unstubAllGlobals())

describe('model HTTP accounting', () => {
  it('counts concurrent calls and retries without recording unrelated fetches or secrets', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { headers: { 'x-request-id': 'provider-id' } })))
    const rows: Record<string, unknown>[] = []
    const recorder = new ModelAccounting(row => rows.push(row))
    const options = (model: string) => ({ model, provider: 'test', messages: [] }) as GenerateOptions
    async function* stream(): AsyncIterable<StreamChunk> {
      await fetch('https://model.example/v1/chat/completions', { body: 'request', method: 'POST', headers: { Authorization: 'secret' } })
      await fetch('https://model.example/v1/chat/completions', { body: 'request', method: 'POST' })
      yield { type: 'usage', usage: { inputTokens: 1, outputTokens: 1, cacheReadTokens: 0, cacheWriteTokens: 0 } }
      yield { type: 'finish', reason: { kind: 'stop' } }
    }
    try {
      await Promise.all(['one', 'two'].map(async model => { for await (const _ of recorder.observe(options(model), stream)) { /* consume */ } }))
      await fetch('https://unrelated.example')
      expect(rows.filter(row => row.event === 'http_started')).toHaveLength(4)
      expect(rows.filter(row => row.event === 'model_call_finished').map(row => row.http_attempts)).toEqual([2, 2])
      expect(new Set(rows.map(row => row.call_id)).size).toBe(2)
      expect(JSON.stringify(rows)).not.toContain('secret')
    } finally { recorder.dispose() }
  })

  it('keeps failed streams unknown while accepting omitted optional cache fields', () => {
    expect(usageEvidence({ inputTokens: 2, outputTokens: 0, cacheReadTokens: 0, cacheWriteTokens: 0 }, true, { kind: 'stop' }).complete).toBe(false)
    expect(usageEvidence({ inputTokens: 2, outputTokens: 1 }, true, { kind: 'stop' }).complete).toBe(true)
    expect(usageEvidence({ inputTokens: 2 }, true, { kind: 'stop' }).complete).toBe(false)
    expect(usageEvidence(null, false, { kind: 'error' }).complete).toBe(false)
    expect(usageEvidence({ inputTokens: 2, outputTokens: 1, cacheReadTokens: 0, cacheWriteTokens: 0 }, true, { kind: 'error' }).complete).toBe(false)
  })
})
