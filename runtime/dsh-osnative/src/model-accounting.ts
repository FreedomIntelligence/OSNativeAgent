import { AsyncLocalStorage } from 'node:async_hooks'
import { createHash, randomUUID } from 'node:crypto'
import { appendFileSync, mkdirSync } from 'node:fs'
import { join } from 'node:path'
import type { GenerateOptions, StreamChunk } from '@deepseek-ai/dsh-llm'

import type { ModelArchive } from './model-archive.js'
import { limitedFetch } from './request-limit.js'
import { normalizeTokenUsage } from './token-usage.js'

type RecordRow = Record<string, unknown>
type CallContext = { callId: string; component: string; model: string; provider: string; sessionId?: string; httpAttempts: number }

/** Observe actual fetch boundaries inside LLM calls. The accounting ledger omits
 * bodies; a separate optional training archive preserves them without rewriting. */
export class ModelAccounting {
  private readonly context = new AsyncLocalStorage<CallContext>()
  private readonly originalFetch = globalThis.fetch
  private readonly wrappedFetch: typeof fetch

  constructor(private readonly record: (row: RecordRow) => void, private readonly archive?: ModelArchive) {
    this.wrappedFetch = async (input, init) => {
      const context = this.context.getStore()
      if (context === undefined) return this.originalFetch(input, init)
      const url = new URL(input instanceof Request ? input.url : String(input))
      url.username = ''; url.password = ''; url.search = ''; url.hash = ''
      const attemptId = randomUUID()
      const start = performance.now()
      const base = { call_id: context.callId, attempt_id: attemptId, component: context.component,
        session_id: context.sessionId ?? null, request_model: context.model, provider: context.provider,
        endpoint: url.toString(), api_format: url.pathname.endsWith('/chat/completions') ? 'chat_completions'
          : url.pathname.endsWith('/responses') ? 'responses' : 'unknown',
        attempt: ++context.httpAttempts,
        request_sha256: typeof init?.body === 'string' ? createHash('sha256').update(init.body).digest('hex') : null }
      this.emit({ ...base, event: 'http_started' })
      const archived = await this.archive?.begin(base, input, init)
      try {
        const response = await limitedFetch(this.originalFetch, input, init)
        const ids = Object.fromEntries(['x-request-id', 'request-id', 'x-shellapi-request-id', 'x-oneapi-request-id', 'apim-request-id']
          .map(key => [key, response.headers.get(key)]).filter(([, value]) => value !== null))
        this.emit({ ...base, event: 'http_headers', http_status: response.status, provider_request_ids: ids,
          elapsed_ms: performance.now() - start })
        return archived?.response(response) ?? response
      } catch (error) {
        archived?.failed()
        // Error messages can contain credentials or request data. Only the type
        // belongs in this ledger; the provider's normal redacted error is separate.
        this.emit({ ...base, event: 'http_failed', error_type: error instanceof Error ? error.name : 'unknown',
          elapsed_ms: performance.now() - start })
        throw error
      }
    }
    globalThis.fetch = this.wrappedFetch
  }

  dispose(): void {
    if (globalThis.fetch === this.wrappedFetch) globalThis.fetch = this.originalFetch
  }

  async *observe(options: GenerateOptions, next: () => AsyncIterable<StreamChunk>): AsyncIterable<StreamChunk> {
    const plugins = options.messages.flatMap(message => 'source' in message ? [message.source] : [])
    const names = plugins.map(source => typeof source === 'object' && source !== null && 'plugin' in source ? source.plugin : '')
    const component = names.includes('dsh-osnative-memory') ? 'memory'
      : names.includes('dsh-osnative-notification-triage') ? 'notification_triage'
      : names.includes('dsh-osnative-session-router') ? 'routing'
      : names.includes('dsh-osnative-intent-review') ? 'intent_review'
        : options.purpose === undefined ? (options.sessionId === undefined ? 'auxiliary_unknown' : 'agent') : String(options.purpose)
    const context: CallContext = { callId: randomUUID(), component, model: options.model, provider: options.provider,
      ...(options.sessionId === undefined ? {} : { sessionId: String(options.sessionId) }), httpAttempts: 0 }
    this.emit({ event: 'model_call_started', call_id: context.callId, component, request_model: options.model,
      provider: options.provider, session_id: context.sessionId ?? null })
    const iterator = this.context.run(context, () => next()[Symbol.asyncIterator]())
    let usage: unknown = null
    let finish: unknown = null
    let visibleOutput = false
    let done = false
    try {
      while (true) {
        const item = await this.context.run(context, () => iterator.next())
        if (item.done) { done = true; break }
        const chunk = item.value as unknown as RecordRow
        if (chunk.type === 'usage') usage = chunk.usage ?? chunk
        if (chunk.type === 'finish') finish = chunk.reason
        if (chunk.type === 'text-delta' || chunk.type === 'reasoning-delta' || chunk.type === 'tool-call-delta'
          || (chunk.type === 'block-start' && chunk.blockType === 'tool-call')) visibleOutput = true
        this.archive?.record({ event: 'model_chunk', call_id: context.callId, chunk: item.value })
        yield item.value
      }
    } finally {
      if (!done && iterator.return !== undefined) await this.context.run(context, () => iterator.return!())
      const evidence = usageEvidence(usage, visibleOutput, finish)
      if (context.httpAttempts !== 1) {
        evidence.complete = false
        ;(evidence.issues as string[]).push(context.httpAttempts === 0 ? 'http_attempts_not_observed' : 'earlier_http_attempt_usage_unknown')
      }
      this.emit({ event: 'model_call_finished', call_id: context.callId, component, request_model: options.model,
        provider: options.provider, session_id: context.sessionId ?? null, stream_exhausted: done,
        http_attempts: context.httpAttempts, http_observed: context.httpAttempts > 0, finish,
        usage, usage_evidence: evidence })
    }
  }

  private emit(row: RecordRow): void {
    this.record({ protocol: 'osnative.model_accounting.v1', recorded_at: new Date().toISOString(), ...row })
    this.archive?.record(row)
  }
}

export function usageEvidence(raw: unknown, visibleOutput: boolean, finish: unknown): RecordRow {
  const usage = normalizeTokenUsage(raw) ?? {}
  const issues: string[] = []
  for (const field of ['inputTokens', 'outputTokens', 'cacheReadTokens', 'cacheWriteTokens']) {
    if (!Number.isSafeInteger(usage[field]) || Number(usage[field]) < 0) issues.push(`missing_${field}`)
  }
  if (visibleOutput && usage.outputTokens === 0) issues.push('nonempty_response_with_zero_output_tokens')
  if (typeof finish !== 'object' || finish === null || !('kind' in finish) || ['error', 'aborted'].includes(String(finish.kind))) issues.push('stream_not_successful')
  return { complete: issues.length === 0, issues, input_tokens_semantics: 'disjoint_uncached_input_plus_cache_read_and_write',
    scope: 'stream-reported usage; a transport failure can still incur unknown provider cost' }
}

export function accountingFile(root: string): (row: RecordRow) => void {
  const directory = join(root, '_requests')
  mkdirSync(directory, { recursive: true, mode: 0o700 })
  return row => appendFileSync(join(directory, 'model-http.jsonl'), `${JSON.stringify(row)}\n`, { mode: 0o600 })
}
