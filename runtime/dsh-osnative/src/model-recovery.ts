import { Context, Service } from '@deepseek-ai/cordis'
import type { Agent, RequestErrorAction } from '@deepseek-ai/dsh-agent'
import type { LlmFailure } from '@deepseek-ai/dsh-llm'

declare module '@deepseek-ai/cordis' {
  interface Context { osModelRecovery: ModelRecoveryService }
}

type RecoveryEvent = {
  turn: number; step: number; provider: string; code: string; recovery: number; delayMs: number
}
declare module '@deepseek-ai/dsh-session' {
  interface SessionEventMap {
    'llm/recovery-wait': RecoveryEvent
    'llm/recovery-started': RecoveryEvent
  }
}

const RECOVERABLE = new Set(['EMPTY_RESPONSE', 'RATE_LIMIT', 'SERVER', 'TIMEOUT', 'TRANSPORT', 'AUTH', 'CONTENT_FILTER'])
// An OpenAI-compatible gateway reports an upstream failure inside a 200 stream
// as a bare message ending in its request id, which the adapter cannot
// classify. Only messages that say the upstream is failing or busy recover;
// Other unclassified failures stay terminal; a content_filter stream finish
// has its own provider code and follows the ordinary recovery path above.
const GATEWAY_REQUEST_ID = /\(request id: [^)]+\)\s*$/u
const GATEWAY_UPSTREAM_FAILURE = /^OpenAI error \(request id: [^)]+\)$|\bupstream\b|temporarily unavailable|\bserver[_ ]error\b|\boverloaded\b|上游|繁忙|稍后重试/iu
const GATEWAY_UPSTREAM_RECOVERIES = 3
// Recovery resends the identical request. A model that answers that request
// with an empty `stop` (seen with Gemini) tends to repeat it, so unbounded
// waits only hold the turn open until the 6 h turn timeout. Fail the turn
// after a few waits instead; the pool can retry the scene from scratch.
const EMPTY_RESPONSE_RECOVERIES = 2

/** Whether a failed model request is worth retrying after the provider's own retries. */
export function recoverableFailure(failure: Pick<LlmFailure, 'code' | 'message'>, previousRecoveries = 0): boolean {
  if (failure.code === 'EMPTY_RESPONSE') return previousRecoveries < EMPTY_RESPONSE_RECOVERIES
  if (RECOVERABLE.has(failure.code)) return true
  const message = String(failure.message ?? '').trim()
  return failure.code === 'PI_AI_ERROR' && GATEWAY_REQUEST_ID.test(message) && GATEWAY_UPSTREAM_FAILURE.test(message)
    && previousRecoveries < GATEWAY_UPSTREAM_RECOVERIES
}
type Pending = RecoveryEvent & { session_id: string; due: number; release(retry: boolean): void }
type Failure = { agent: Agent; turn: number; step: number; provider: string; failure: LlmFailure; signal: AbortSignal }

export function modelRetrySettings(env: NodeJS.ProcessEnv = process.env) {
  const integer = (key: string, fallback: number, min: number, max: number): number => {
    const raw = env[key] ?? String(fallback)
    if (!/^(0|[1-9][0-9]*)$/u.test(raw) || Number(raw) < min || Number(raw) > max) {
      throw new Error(`${key} must be an integer between ${min} and ${max}`)
    }
    return Number(raw)
  }
  return {
    max_retries: integer('OSA_MODEL_MAX_RETRIES', 10, 0, 100),
    first_request_timeout_s: integer('OSA_MODEL_FIRST_REQUEST_TIMEOUT_S', 120, 1, 600),
    retry_request_timeout_s: integer('OSA_MODEL_RETRY_REQUEST_TIMEOUT_S', 150, 1, 600),
    recovery_wait_s: integer('OSA_MODEL_RECOVERY_WAIT_S', 0, 0, 3600),
  }
}

/** Keep a failed request inside its existing live turn after normal retries.
 * This is live-process recovery, not a VM/process restart checkpoint. It never
 * submits a Query, changes the prompt, advances the world, or executes a tool. */
export class ModelRecoveryService extends Service {
  private readonly lifetime = new AbortController()
  private readonly pending = new Map<string, Pending>()
  private readonly active = new Set<Promise<RequestErrorAction>>()

  constructor(ctx: Context, readonly waitMs = modelRetrySettings().recovery_wait_s * 1000) {
    super(ctx, 'osModelRecovery')
    if (!Number.isSafeInteger(waitMs) || waitMs < 0 || waitMs > 3_600_000) throw new Error('Invalid model recovery wait')
    ctx.on('agent/request-error', (payload, next) => {
      const operation = this.recover(payload, next)
      this.active.add(operation)
      void operation.finally(() => this.active.delete(operation)).catch(() => undefined)
      return operation
    })
    ctx.effect(() => () => this.dispose(), 'osModelRecovery.dispose()')
  }

  async dispose(): Promise<void> {
    this.lifetime.abort()
    for (const entry of [...this.pending.values()]) entry.release(false)
    await Promise.allSettled([...this.active])
  }

  status() {
    return { enabled: this.waitMs > 0, wait_ms: this.waitMs, checkpoint_scope: 'live_process_only',
      pending: [...this.pending.values()].map(({ release: _, due, ...entry }) => ({
        ...entry, retry_in_ms: Math.max(0, Math.ceil(due - performance.now())),
      })) }
  }

  resumeNow(): number {
    const count = this.pending.size
    for (const entry of [...this.pending.values()]) entry.release(true)
    return count
  }

  private async recover(payload: Failure, next: () => Promise<RequestErrorAction>): Promise<RequestErrorAction> {
    const delegated = await next()
    if (delegated?.kind === 'retry') return delegated
    const { agent, turn, step, provider, failure, signal } = payload
    if (!this.waitMs || signal.aborted || this.lifetime.signal.aborted) return
    const previous = agent.session.events.findLast(event => event.type === 'llm/recovery-wait'
      && event.data.turn === turn && event.data.step === step && event.data.provider === provider)
    if (!recoverableFailure(failure, previous?.type === 'llm/recovery-wait' ? previous.data.recovery : 0)) return
    const data: RecoveryEvent = { turn, step, provider, code: failure.code,
      recovery: previous?.type === 'llm/recovery-wait' ? previous.data.recovery + 1 : 1, delayMs: this.waitMs }
    const key = `${agent.id}:${turn}:${step}`
    let resolveWait!: (retry: boolean) => void
    const promise = new Promise<boolean>(resolve => { resolveWait = resolve })
    let done = false
    const onAbort = () => release(false)
    const timer = setTimeout(() => release(true), this.waitMs)
    const release = (retry: boolean) => {
      if (done) return
      done = true
      clearTimeout(timer)
      signal.removeEventListener('abort', onAbort)
      this.lifetime.signal.removeEventListener('abort', onAbort)
      this.pending.delete(key)
      resolveWait(retry)
    }
    this.pending.set(key, { ...data, session_id: String(agent.id), due: performance.now() + this.waitMs, release })
    signal.addEventListener('abort', onAbort, { once: true })
    this.lifetime.signal.addEventListener('abort', onAbort, { once: true })
    if (signal.aborted || this.lifetime.signal.aborted) release(false)
    try {
      agent.session.append('llm/recovery-wait', data)
      await this.ctx.sessions.flush(agent.session)
      if (!await promise || signal.aborted || this.lifetime.signal.aborted) return
      agent.session.append('llm/recovery-started', data)
      await this.ctx.sessions.flush(agent.session)
      return { kind: 'retry' }
    } finally { release(false) }
  }
}
