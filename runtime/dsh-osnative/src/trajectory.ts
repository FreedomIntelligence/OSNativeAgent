import { createHash } from 'node:crypto'
import { appendFileSync, existsSync, lstatSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { Context, Service } from '@deepseek-ai/cordis'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import z from '@deepseek-ai/schemastery'
import { sessionEvents } from './harness.js'
import { normalizeTokenUsage } from './token-usage.js'
import type { JsonObject, JsonValue, WireFrame } from './wire.js'
import './link.js'
import './sessions.js'

declare module '@deepseek-ai/cordis' {
  interface Context { osTrajectory: TrajectoryRecorder }
}

export const TRAJECTORY_FILES = ['model.jsonl', 'tools.jsonl', 'events.jsonl', 'metrics.json', 'session.json', 'android-audit-export.jsonl', 'catalog.jsonl', 'authorization.jsonl', 'activation.jsonl'] as const

export interface TrajectoryConfig {
  readonly trajectoryRoot?: string
}

export const TrajectoryConfig: z<TrajectoryConfig> = z.object({
  trajectoryRoot: z.string(),
})

/**
 * Writes one replayable, redacted run directory per Android-owned DSH Session.
 * DeepSeekHarness remains the authoritative Session store; these JSONL files
 * are the benchmark/export view and never contain Android pairing credentials
 * or image base64.
 */
export class TrajectoryRecorder extends Service {
  private readonly root: string
  private readonly summaries = new Map<string, { session: Session; metrics: SessionMetricsAccumulator; count: number; first: SessionEvent | undefined; last: SessionEvent | undefined }>()
  private readonly pendingSummaries = new Set<string>()
  private summaryTimer: ReturnType<typeof setTimeout> | undefined

  constructor(ctx: Context, readonly config: TrajectoryConfig) {
    super(ctx, 'osTrajectory')
    this.root = resolve(config.trajectoryRoot ?? join(process.env.DSH_HOME ?? process.cwd(), 'runs'))
    mkdirSync(this.root, { recursive: true, mode: 0o700 })
    ctx.on('session/event', (session, event) => this.sessionEvent(session, event))
    ctx.effect(() => () => {
      clearTimeout(this.summaryTimer)
      this.flushSummaries()
      this.summaries.clear()
    })
    for (const type of ['query', 'session.event', 'tools.snapshot', 'audit.entry'] as const) {
      ctx.effect(() => ctx.osAndroid.onFrame(type, frame => this.androidFrame(frame)), `osTrajectory.${type}()`)
    }
  }

  /** Synchronous with the recorder's writes; export only the redacted evidence surface. */
  snapshot(sessionId: string): JsonObject {
    if (!/^osa_[A-Za-z0-9-]{8,116}$/u.test(sessionId)) throw new Error('Invalid trajectory Session id')
    this.flushSummaries(sessionId)
    const files: JsonObject = {}
    let bytes = 0
    for (const name of [...TRAJECTORY_FILES.map(file => `${sessionId}/${file}`), '_routing/router.jsonl', '_notification_triage/decisions.jsonl', '_memory/memory.jsonl', '_requests/model-http.jsonl']) {
      const path = join(this.root, name)
      if (!existsSync(path)) continue
      const stat = lstatSync(path)
      if (!stat.isFile()) throw new Error('Trajectory export requires regular files')
      bytes += stat.size
      if (bytes > 64 * 1024 * 1024) throw new Error('Trajectory export exceeds 64 MiB')
      files[name] = readFileSync(path, 'utf8')
    }
    return { session_id: sessionId, captured_at: new Date().toISOString(), files }
  }

  /** Sidecar annotations never rewrite raw Android events or the model journal. */
  activation(body: JsonObject, decision: JsonObject): void {
    const sessionId = String(body.session_id)
    if (!/^osa_[A-Za-z0-9-]{8,116}$/u.test(sessionId)) return
    this.append(sessionId, 'activation.jsonl', { protocol: 'osnative.activation.v1', recorded_at_host: new Date().toISOString(),
      event_id: body.event_id ?? null, observation_id: body.observation_id ?? null,
      occurred_at_device: body.occurred_at ?? null, raw_event: sanitize(body), ...sanitize(decision) as JsonObject })
  }

  private sessionEvent(session: Session, event: SessionEvent): void {
    if (!this.ctx.osSessions.owns(this.ctx.agents.get(session.id))) return
    const metadata = asRecord(event)
    const base = {
      recorded_at: new Date().toISOString(),
      session_id: String(session.id),
      event_seq: event.seq,
      event_time: new Date(event.time).toISOString(),
      event_type: event.type,
      surfaceOp: metadata?.surfaceOp,
      sourceEventSeqs: metadata?.sourceEventSeqs,
      data: sanitize(event.data),
    }
    if (event.type === 'tool/call' || event.type === 'tool/result') {
      this.append(String(session.id), 'tools.jsonl', base)
    } else if (
      event.type === 'user/message'
      || event.type === 'agent/inbox/spliced'
      || event.type === 'request/header'
      || event.type === 'assistant/message'
      || event.type === 'turn/start'
      || event.type === 'turn/end'
      || event.type === 'step/start'
      || event.type === 'step/end'
      // Emitted by the installed harness, but absent from its SessionEvent
      // declaration. Preserve the runtime events without widening that union.
      || ['llm/retry', 'llm/retry-started', 'llm/recovery-wait', 'llm/recovery-started'].includes(event.type)
    ) {
      this.append(String(session.id), 'model.jsonl', base)
    }
    this.writeSummary(String(session.id), session)
  }

  private androidFrame(frame: WireFrame): void {
    const explicitSession = stringField(frame.body, 'session_id')
    const queryId = frame.type === 'query' ? stringField(frame.body, 'query_id') : undefined
    const sessionId = explicitSession ?? (queryId === undefined
      ? undefined
      : `osa_${createHash('sha256').update(queryId).digest('hex').slice(0, 32)}`)
    if (sessionId === undefined) {
      if (frame.type === 'tools.snapshot') this.append('_catalog', 'catalog.jsonl', frameRecord(frame))
      return
    }
    const file = frame.type === 'audit.entry'
      ? 'android-audit-export.jsonl'
      : frame.type === 'tools.snapshot' ? 'catalog.jsonl' : 'events.jsonl'
    this.append(sessionId, file, frameRecord(frame))
  }

  private append(sessionId: string, file: string, value: unknown): void {
    const directory = this.directory(sessionId)
    appendFileSync(join(directory, file), `${JSON.stringify(sanitize(value))}\n`, { encoding: 'utf8', mode: 0o600 })
  }

  private writeSummary(sessionId: string, session: Session): void {
    const events = sessionEvents(session)
    let state = this.summaries.get(sessionId)
    // A reload/compaction or replacement invalidates the append-only cache.
    if (state === undefined || state.session !== session || events.length < state.count
      || events[0] !== state.first || (state.count > 0 && events[state.count - 1] !== state.last)) {
      state = { session, metrics: new SessionMetricsAccumulator(), count: 0, first: undefined, last: undefined }
      this.summaries.set(sessionId, state)
    }
    // Keep a bounded LRU of counters; evicted sessions keep their saved summary
    // and rebuild from the authoritative Session if they receive another event.
    this.summaries.delete(sessionId)
    this.summaries.set(sessionId, state)
    while (this.summaries.size > 64) {
      const oldest = this.summaries.keys().next().value!
      this.flushSummaries(oldest)
      this.summaries.delete(oldest)
    }
    state.metrics.append(events.slice(state.count))
    state.count = events.length
    state.first = events[0]
    state.last = events.at(-1)
    this.pendingSummaries.add(sessionId)
    if (events.at(-1)?.type === 'turn/end') this.flushSummaries(sessionId)
    else if (this.summaryTimer === undefined) {
      this.summaryTimer = setTimeout(() => { this.summaryTimer = undefined; this.flushSummaries() }, 250)
      this.summaryTimer.unref()
    }
  }

  private flushSummaries(sessionId?: string): void {
    for (const id of sessionId === undefined ? [...this.pendingSummaries] : [sessionId]) {
      if (!this.pendingSummaries.delete(id)) continue
      const state = this.summaries.get(id)
      if (state === undefined) continue
      const directory = this.directory(id)
      writeFileSync(join(directory, 'session.json'), `${JSON.stringify({
        session_id: id,
        updated_at: new Date().toISOString(),
        event_count: state.count,
        storage: 'DeepSeekHarness authoritative Session plus redacted JSONL export',
      }, null, 2)}\n`, { encoding: 'utf8', mode: 0o600 })
      writeFileSync(join(directory, 'metrics.json'), `${JSON.stringify(
        state.metrics.snapshot(), null, 2,
      )}\n`, { encoding: 'utf8', mode: 0o600 })
    }
  }

  private directory(sessionId: string): string {
    const safe = sessionId.replace(/[^A-Za-z0-9_.-]/gu, '_').slice(0, 120) || '_unknown'
    const directory = join(this.root, safe)
    mkdirSync(directory, { recursive: true, mode: 0o700 })
    return directory
  }
}

/** Aggregate only counters present in the authoritative DSH Session events. */
export function deriveSessionMetrics(events: readonly SessionEvent[]): JsonObject {
  const metrics = new SessionMetricsAccumulator()
  metrics.append(events)
  return metrics.snapshot()
}

/** Append-only counters; projection costs do not grow with trajectory length. */
export class SessionMetricsAccumulator {
  private turns = 0
  private steps = 0
  private terminalActions = 0
  private modelResponses = 0
  private initialQueries = 0
  private eventWakeups = 0
  private toolCalls = 0
  private toolResults = 0
  private questionItems = 0
  private coveredQuestionCalls = 0
  private successfulToolResults = 0
  private unsuccessfulToolResults = 0
  private firstTime: number | undefined
  private lastTime: number | undefined
  private readonly rounds = new Set<string>()
  private readonly callsByName: Record<string, number> = {}
  private readonly usage: Record<string, number> = {}
  private readonly usageCalls: Record<string, number> = {}
  private readonly toolSurface = { count: 0, first: null as { total: number; app: number } | null,
    latest: null as { total: number; app: number } | null, minTotal: null as number | null,
    maxTotal: null as number | null, minApp: null as number | null, maxApp: null as number | null }

  append(events: readonly SessionEvent[]): void {
    for (const event of events) this.add(event)
  }

  private add(event: SessionEvent): void {
    // Retention and compaction append context projections of earlier events.
    // These carry the original receipt; they are not new model/tool actions.
    const metadata = asRecord(event)
    const sources = metadata?.sourceEventSeqs
    if (asRecord(metadata?.surfaceOp)?.op === 'replace' && Array.isArray(sources) && sources.length) return
    this.firstTime = this.firstTime === undefined ? event.time : Math.min(this.firstTime, event.time)
    this.lastTime = this.lastTime === undefined ? event.time : Math.max(this.lastTime, event.time)
    const data = asRecord(event.data)
    if (event.type === 'turn/start') this.turns += 1
    if (event.type === 'step/start') this.steps += 1
    if (event.type === 'turn/end' && asRecord(data?.reason)?.kind === 'completed') this.terminalActions += 1
    if (event.type === 'assistant/message') {
      this.modelResponses += 1
      const row = normalizeTokenUsage(data?.usage)
      if (row !== undefined) {
        for (const key of ['inputTokens', 'outputTokens', 'cacheReadTokens', 'cacheWriteTokens']) {
          const value = nonnegativeInteger(row[key])
          if (value !== undefined) {
            this.usage[key] = (this.usage[key] ?? 0) + value
            this.usageCalls[key] = (this.usageCalls[key] ?? 0) + 1
          }
        }
      }
    }
    if (event.type === 'request/header') {
      const names = requestHeaderToolNames(data)
      if (names !== undefined) {
        const value = { total: names.length, app: names.filter(name => name.startsWith('app_')).length }
        this.toolSurface.count += 1
        this.toolSurface.first ??= value
        this.toolSurface.latest = value
        this.toolSurface.minTotal = Math.min(this.toolSurface.minTotal ?? value.total, value.total)
        this.toolSurface.maxTotal = Math.max(this.toolSurface.maxTotal ?? value.total, value.total)
        this.toolSurface.minApp = Math.min(this.toolSurface.minApp ?? value.app, value.app)
        this.toolSurface.maxApp = Math.max(this.toolSurface.maxApp ?? value.app, value.app)
      }
    }
    if (event.type === 'user/message') {
      const source = asRecord(data?.source)
      if (source?.kind === 'android_query') this.initialQueries += 1
      if (source?.kind === 'android_event') this.eventWakeups += 1
    }
    if (event.type === 'tool/call') {
      this.toolCalls += 1
      const name = typeof data?.name === 'string' ? data.name : 'unknown'
      this.callsByName[name] = (this.callsByName[name] ?? 0) + 1
      if (name === 'ask_user_question') {
        let raw: unknown = data?.arguments
        if (typeof raw === 'string') {
          try { raw = JSON.parse(raw) } catch { raw = undefined }
        }
        const questions = asRecord(raw)?.questions
        if (Array.isArray(questions) && questions.length > 0) {
          this.questionItems += questions.length
          this.coveredQuestionCalls += 1
        }
      }
      const turn = nonnegativeInteger(data?.turn)
      const step = nonnegativeInteger(data?.step)
      if (turn !== undefined && turn > 0 && step !== undefined && step > 0) {
        this.rounds.add(`${turn}:${step}`)
      }
    }
    if (event.type === 'tool/result') {
      this.toolResults += 1
      const status = findBrokerStatus(data)
      if (status === 'success') this.successfulToolResults += 1
      else if (status !== undefined) this.unsuccessfulToolResults += 1
    }
  }

  snapshot(): JsonObject {
    const { turns, steps, terminalActions, modelResponses, initialQueries, eventWakeups, toolCalls, toolResults, successfulToolResults, unsuccessfulToolResults, firstTime, lastTime, rounds, callsByName, usage, usageCalls, toolSurface } = this
    const complete = (key: string): number | null =>
      modelResponses > 0 && usageCalls[key] === modelResponses ? usage[key] ?? null : null
    const uncachedInput = complete('inputTokens')
    const cacheRead = complete('cacheReadTokens')
    const cacheWrite = complete('cacheWriteTokens')
    // DSH TokenUsage buckets are disjoint; prompt/input totals include cache.
    const input = uncachedInput === null || cacheRead === null || cacheWrite === null ? null
      : uncachedInput + cacheRead + cacheWrite
    const output = complete('outputTokens')
    return {
      format: 'osnative-session-metrics',
      updated_at: new Date().toISOString(),
      turns,
      steps: toolCalls + terminalActions,
      step_unit: 'executable_action',
      reasoning_steps: steps,
      terminal_actions: terminalActions,
      model_responses: modelResponses,
      initial_query_inputs: initialQueries,
      event_wakeup_inputs: eventWakeups,
      tool_calls: toolCalls,
      tool_results: toolResults,
      successful_tool_results: successfulToolResults,
      unsuccessful_tool_results: unsuccessfulToolResults,
      tool_use_rounds: rounds.size,
      tool_calls_by_name: { ...callsByName },
      ask_user_count: this.coveredQuestionCalls === (callsByName.ask_user_question ?? 0) ? this.questionItems : null,
      known_ask_user_count: this.questionItems,
      ask_user_call_count: callsByName.ask_user_question ?? 0,
      ask_user_count_complete: this.coveredQuestionCalls === (callsByName.ask_user_question ?? 0),
      ask_user_count_unit: 'individual_question',
      ask_user_count_source: 'ask_user_question_tool_arguments',
      elapsed_ms: firstTime === undefined || lastTime === undefined ? 0 : Math.max(0, lastTime - firstTime),
      tool_surface: {
        snapshot_count: toolSurface.count,
        first: toolSurface.first === null ? null : { ...toolSurface.first },
        latest: toolSurface.latest === null ? null : { ...toolSurface.latest },
        min_total: toolSurface.minTotal,
        max_total: toolSurface.maxTotal,
        min_app: toolSurface.minApp,
        max_app: toolSurface.maxApp,
      },
      token_usage: {
        available: input !== null || output !== null,
        source: input !== null || output !== null ? 'model_gateway_usage' : 'unavailable',
        input_tokens_semantics: 'includes_cache_read_and_write',
        uncached_input_tokens: uncachedInput,
        input_tokens: input,
        output_tokens: output,
        cache_read_tokens: complete('cacheReadTokens'),
        cache_write_tokens: complete('cacheWriteTokens'),
        total_tokens: input === null || output === null ? null : input + output,
      },
      token_usage_coverage: {
        model_responses: modelResponses,
        reported_calls: { ...usageCalls },
        known_sums: { ...usage },
        complete: input !== null && output !== null,
      },
    }
  }
}

function requestHeaderToolNames(data: Record<string, unknown> | undefined): string[] | undefined {
  const header = asRecord(data?.header)
  if (!Array.isArray(header?.tools)) return undefined
  const names: string[] = []
  for (const value of header.tools) {
    const name = asRecord(value)?.name
    if (typeof name === 'string') names.push(name)
  }
  return names
}

function frameRecord(frame: WireFrame): JsonObject {
  return {
    recorded_at: new Date().toISOString(),
    message_id: frame.message_id,
    type: frame.type,
    body: sanitize(frame.body) as JsonValue,
  }
}

function sanitize(value: unknown, key = ''): unknown {
  // Usage counters such as inputTokens/outputTokens are evaluation evidence,
  // not credentials. Redact only authentication-bearing token fields.
  if (/credential|secret|api[_-]?key|authorization|password|otp|(?:access|refresh|auth|benchmark|agent[_-]?client)[_-]?token|data_base64/iu.test(key)) {
    return '<redacted>'
  }
  if (typeof value === 'string') {
    return value
      .replace(/sk-[A-Za-z0-9_-]{16,}/gu, '<redacted-api-key>')
      .replace(/\b\d{17}[0-9Xx]\b/gu, '<redacted-id>')
      .replace(/((?:\botp\b|verification\s+code|验证码)\s*[:：=]?\s*)\d{6}\b/giu, '$1<redacted-otp>')
  }
  if (value === null || typeof value === 'boolean' || typeof value === 'number') return value
  if (Array.isArray(value)) return value.map(item => sanitize(item))
  if (typeof value === 'object' && value !== null) {
    const output: Record<string, unknown> = {}
    for (const [name, child] of Object.entries(value)) output[name] = sanitize(child, name)
    return output
  }
  return String(value)
}

function stringField(object: JsonObject, key: string): string | undefined {
  const value = object[key]
  return typeof value === 'string' && value.length > 0 ? value : undefined
}

function asRecord(value: unknown): Record<string, unknown> | undefined {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : undefined
}

function nonnegativeInteger(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 0 ? value : undefined
}

function findBrokerStatus(value: unknown, depth = 0): string | undefined {
  if (depth > 10) return undefined
  if (typeof value === 'string' && value.length <= 1024 * 1024) {
    try {
      const parsed: unknown = JSON.parse(value)
      const row = asRecord(parsed)
      return typeof row?.status === 'string' ? row.status : undefined
    } catch {
      return undefined
    }
  }
  if (Array.isArray(value)) {
    for (const child of value) {
      const status = findBrokerStatus(child, depth + 1)
      if (status !== undefined) return status
    }
    return undefined
  }
  const row = asRecord(value)
  if (row === undefined) return undefined
  for (const child of Object.values(row)) {
    const status = findBrokerStatus(child, depth + 1)
    if (status !== undefined) return status
  }
  return undefined
}
