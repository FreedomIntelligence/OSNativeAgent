import { modelRequestOptions } from './model-options.js'
import { randomBytes, randomUUID } from 'node:crypto'
import { observationMode } from './observation-mode.js'
import { createServer, type IncomingMessage, type Server, type ServerResponse } from 'node:http'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { Context, Service } from '@deepseek-ai/cordis'
import { appfunctionSurface, surfaceMetadata } from './appfunction-surface.js'
import { nativeOperationsMetadata } from './native-operations.js'
import { eventSourcesMetadata } from './event-sources.js'
import { taskLayerMetadata } from './task-layer.js'
import z from '@deepseek-ai/schemastery'
import type { JsonObject } from './wire.js'
import { CLIENT_ANSWERS_PROTOCOL, ClientEventCursorError, SessionRoutingUnavailable, type ClientQueryRoute, type ClientSessionEventsResponse, type ClientUserAnswersResponse } from './sessions.js'
import { AndroidOfflineError } from './link.js'
import './appfn-bridge.js'
import './trajectory.js'
import './memory.js'
import { modelRetrySettings } from './model-recovery.js'
import { CLIENT_DELIVERIES_PROTOCOL, DeliveryCursorAheadError, type ClientDeliveriesResponse } from './public-deliveries.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osClient: AgentClientService
  }
}

export interface AgentClientConfig {
  readonly portableSystemInstructions?: boolean
  readonly clientBindHost?: string
  readonly clientPort?: number
  readonly clientTokenPath?: string
}

export const AgentClientConfig: z<AgentClientConfig> = z.object({
  clientBindHost: z.string().default(process.env.OSA_CLIENT_BIND_HOST ?? '127.0.0.1'),
  clientPort: z.number().step(1).min(1024).max(65535).default(37438),
  clientTokenPath: z.string(),
})

/**
 * Authenticated API for submitting a plain user Query from a local client.
 * Android UI, Python, CLI and services all converge on Android's same
 * activation gate and Query queue. This API has no tool executor or direct
 * device access; DynamicBench is only one ordinary caller.
 */
export class AgentClientService extends Service {
  private readonly server: Server
  private readonly token: string

  constructor(ctx: Context, readonly config: AgentClientConfig) {
    super(ctx, 'osClient')
    const host = config.clientBindHost ?? '127.0.0.1'
    if (!['127.0.0.1', '::1', 'localhost'].includes(host)) {
      throw new Error('Agent Client API must bind to the local computer')
    }
    const tokenPath = resolve(
      config.clientTokenPath ?? join(process.env.DSH_HOME ?? process.cwd(), 'agent-client.token'),
    )
    this.token = loadOrCreateToken(tokenPath)
    this.server = createServer((request, response) => {
      void this.handle(request, response).catch((error: unknown) => {
        this.respond(response, 500, {
          error: 'INTERNAL_ERROR',
          message: error instanceof Error ? error.message.slice(0, 500) : String(error).slice(0, 500),
        })
      })
    })
    ctx.effect(() => {
      this.server.listen(config.clientPort ?? 37438, host, () => {
        ctx.logger.info(`Agent Client API listening on ${host}:${config.clientPort ?? 37438}`)
      })
      return () => new Promise<void>(resolveClose => this.server.close(() => resolveClose()))
    }, 'osClient.lifecycle()')
  }

  private async handle(request: IncomingMessage, response: ServerResponse): Promise<void> {
    if (!this.authorized(request)) {
      this.respond(response, 401, { error: 'UNAUTHORIZED' })
      return
    }
    const url = new URL(request.url ?? '/', 'http://127.0.0.1')
    if (request.method === 'POST' && url.pathname === '/v1/authorization') {
      if (!this.ctx.osAuthorization) {
        this.respond(response, 409, { error: 'AUTHORIZATION_DISABLED' })
        return
      }
      const body = await readBody(request)
      try { this.respond(response, 200, this.ctx.osAuthorization.manage(body)) }
      catch (error) { this.respond(response, 400, { error: 'INVALID_AUTHORIZATION_REQUEST',
        message: error instanceof Error ? error.message : String(error) }) }
      return
    }
    if (request.method === 'GET' && url.pathname === '/v1/status') {
      let androidConnected = this.ctx.osAndroid.connected
      let androidStatus: JsonObject = { agent_enabled: false, accessibility_connected: false }
      if (androidConnected) {
        try {
          const frame = await this.ctx.osAndroid.request(
            'client.control',
            { operation: 'status' },
            ['client.control.result'],
            { timeoutMs: 10_000 },
          )
          androidStatus = frame.body
        } catch (error) {
          if (!(error instanceof AndroidOfflineError)) throw error
          androidConnected = false
        }
      }
      const activity = this.ctx.osSessions.activityStatus?.()
      if (activity && activity.pending !== null && typeof activity.pending === 'object' && !Array.isArray(activity.pending)) {
        const count = androidStatus.pending_delivery_count
        // Durable Android outbox entries are already-arrived work, even while
        // transport retries back off. Unknown is never evidence of an empty
        // outbox; keep it explicit so modern clients fail closed.
        activity.pending.android_delivery = androidConnected && typeof count === 'number'
          && Number.isSafeInteger(count) && count >= 0 ? count : null
        activity.idle = Object.values(activity.pending).every(value => value === 0)
      }
      this.respond(response, 200, {
        ...androidStatus,
        capability_catalog: this.ctx.osCapabilities?.status() ?? { ready: false },
        appfunctions_bridge: await this.ctx.appfnBridge?.status() ?? { enabled: false },
        memory: this.ctx.osMemory?.status(),
        tasks: this.ctx.osTasks?.status(),
        runtime: {
          activity,
          ...(this.ctx.osAuthorization ? { authorization: {
            enabled: true, allow_observation: this.ctx.osAuthorization.config.allowObservation !== false,
          } } : {}),
          user_answer_api: CLIENT_ANSWERS_PROTOCOL,
          user_answer_stream_id: this.ctx.osSessions.clientAnswerStreamId(),
          user_delivery_api: CLIENT_DELIVERIES_PROTOCOL,
          user_delivery_stream_id: this.ctx.osSessions.clientDeliveryStreamId(),
          deployment: process.env.OSA_RUNTIME_MODE ?? 'host',
          model: process.env.OSA_MODEL_ID ?? null,
          intent_review: { enabled: this.ctx.get('osIntentReview') !== undefined },
          request_gate: process.env.OSA_RATE_LIMIT_URL ?? null,
          request_gate_id: process.env.OSA_RATE_LIMIT_ID ?? null,
          model_input: observationMode() === 'text' ? 'text' : 'text,image',
          observation_mode: observationMode(),
          appfunction_surface: appfunctionSurface(),
          appfunction_surface_metadata: surfaceMetadata(),
          native_operations: nativeOperationsMetadata(),
          event_sources: eventSourcesMetadata(),
          task_layer: taskLayerMetadata(),
          activation_mode: this.ctx.osTasks?.rolling?.mode ?? 'standard',
          api: process.env.OSA_MODEL_API ?? 'openai-completions',
          reasoning_effort: process.env.OSA_MODEL_REASONING_EFFORT ?? null,
          temperature: process.env.OSA_MODEL_TEMPERATURE === undefined ? null : Number(process.env.OSA_MODEL_TEMPERATURE),
          max_tokens: modelRequestOptions().maxTokens ?? null,
          model_recovery: this.ctx.osModelRecovery?.status(),
          model_request_policy: modelRetrySettings(),
          tls_clock: process.env.OSA_TLS_CLOCK_ACTIVE ?? 'system-wall-clock',
          system_instruction_transport: this.config.portableSystemInstructions === true
            ? 'system_and_runtime_context' : 'system_role',
        },
        android_connected: androidConnected && this.ctx.osAndroid.connected,
      })
      return
    }
    if (request.method === 'GET' && url.pathname === '/v1/deliveries') {
      let after: number
      try { after = parseDeliveriesRequest(url) }
      catch {
        this.respond(response, 400, { error: 'INVALID_DELIVERIES_REQUEST' })
        return
      }
      try { this.respond(response, 200, this.ctx.osSessions.readClientDeliveries(after)) }
      catch (error: unknown) {
        if (error instanceof DeliveryCursorAheadError) {
          this.respond(response, 409, { error: 'CURSOR_AHEAD', event_seq: error.eventSeq })
          return
        }
        throw error
      }
      return
    }
    if (request.method === 'GET' && url.pathname === '/v1/sessions') {
      this.respond(response, 200, this.ctx.osSessions.clientSessionDirectory())
      return
    }
    if (request.method === 'GET' && url.pathname.endsWith('/answers')) {
      let input: ReturnType<typeof parseSessionAnswersRequest>
      try {
        input = parseSessionAnswersRequest(url)
      } catch {
        this.respond(response, 400, { error: 'INVALID_ANSWERS_REQUEST' })
        return
      }
      try {
        const result = await this.ctx.osSessions.readClientAnswers(input.sessionId, input.after)
        if (result === undefined) this.respond(response, 404, { error: 'SESSION_NOT_FOUND',
          protocol: CLIENT_ANSWERS_PROTOCOL, stream_id: this.ctx.osSessions.clientAnswerStreamId() })
        else this.respond(response, 200, result)
      } catch (error: unknown) {
        if (error instanceof ClientEventCursorError) {
          this.respond(response, 409, { error: 'CURSOR_AHEAD', event_seq: error.eventSeq })
          return
        }
        throw error
      }
      return
    }
    if (request.method === 'GET' && url.pathname.startsWith('/v1/trajectories/')) {
      const sessionId = url.pathname.slice('/v1/trajectories/'.length)
      if (!/^osa_[A-Za-z0-9-]{8,116}$/u.test(sessionId)) {
        this.respond(response, 400, { error: 'INVALID_SESSION_ID' })
        return
      }
      this.respond(response, 200, this.ctx.osTrajectory.snapshot(sessionId))
      return
    }
    if (request.method === 'GET' && url.pathname.startsWith('/v1/sessions/')) {
      let input: SessionEventsRequest
      try {
        input = parseSessionEventsRequest(url)
      } catch (error: unknown) {
        this.respond(response, 400, {
          error: 'INVALID_EVENTS_REQUEST',
          message: error instanceof Error ? error.message : String(error),
        })
        return
      }
      const abortController = new AbortController()
      const abort = (): void => abortController.abort()
      response.once('close', abort)
      try {
        const result = await this.ctx.osSessions.readClientEvents(
          input.sessionId,
          input.after,
          input.waitMs,
          abortController.signal,
        )
        if (abortController.signal.aborted || response.destroyed) return
        if (result === undefined) {
          this.respond(response, 404, { error: 'SESSION_NOT_FOUND' })
          return
        }
        this.respond(response, 200, result)
      } catch (error: unknown) {
        if (abortController.signal.aborted || response.destroyed) return
        if (error instanceof ClientEventCursorError) {
          this.respond(response, 409, { error: 'CURSOR_AHEAD', event_seq: error.eventSeq })
          return
        }
        throw error
      } finally {
        response.off('close', abort)
      }
      return
    }
    if (request.method !== 'POST' || !['/v1/query', '/v1/control'].includes(url.pathname)) {
      this.respond(response, 404, { error: 'NOT_FOUND' })
      return
    }
    const body = await readBody(request)
    if (url.pathname === '/v1/control') {
      const operation = body.operation
      if (!['enable', 'disable', 'clear', 'status', 'restart_runtime', 'resume_model_requests'].includes(String(operation))) {
        this.respond(response, 400, { error: 'INVALID_OPERATION' })
        return
      }
      if (operation === 'resume_model_requests') {
        this.respond(response, 200, { ok: true, operation,
          resumed: this.ctx.osModelRecovery?.resumeNow() ?? 0 })
        return
      }
      if (operation === 'restart_runtime') {
        this.respond(response, 202, { ok: true, operation: 'restart_runtime' })
        const timer = setTimeout(() => process.exit(75), 100)
        timer.unref()
        return
      }
      const frame = await this.ctx.osAndroid.request(
        'client.control',
        { operation: String(operation) },
        ['client.control.result'],
        { timeoutMs: 30_000 },
      )
      if (frame.body.ok === true && (operation === 'enable' || operation === 'disable' || operation === 'clear')) {
        this.ctx.osSessions.setNotificationActivation(operation === 'enable')
      }
      if (operation === 'clear' && frame.body.ok === true) {
        await this.ctx.osSessions.clearActive()
        const memory = this.ctx.osMemory?.status()
        if (memory !== undefined && (memory.entry_count !== 0 || memory.pending_recaps !== 0)) {
          throw new Error('Runtime clear did not isolate long-term memory')
        }
        const tasks = this.ctx.osTasks?.status()
        if (tasks !== undefined && (tasks.task_count !== 0 || tasks.open_task_count !== 0)) {
          throw new Error('Runtime clear did not isolate task records')
        }
        this.respond(response, 200, { ...frame.body, memory, tasks,
          user_answer_api: CLIENT_ANSWERS_PROTOCOL,
          user_answer_stream_id: this.ctx.osSessions.clientAnswerStreamId(),
          user_delivery_api: CLIENT_DELIVERIES_PROTOCOL,
          user_delivery_stream_id: this.ctx.osSessions.clientDeliveryStreamId() })
        return
      }
      this.respond(response, frame.body.ok === true ? 200 : 409, frame.body)
      return
    }

    const text = typeof body.text === 'string' ? body.text.trim() : ''
    if (text.length === 0 || text.length > 16 * 1024) {
      this.respond(response, 400, { error: 'INVALID_QUERY' })
      return
    }
    // Check Android's authoritative activation gate before any auxiliary
    // routing model sees the user text. Android still checks again when it
    // accepts the queued Query, closing the small status-to-submit race.
    const gate = await this.ctx.osAndroid.request(
      'client.control',
      { operation: 'status' },
      ['client.control.result'],
      { timeoutMs: 10_000 },
    )
    if (gate.body.agent_enabled !== true) {
      this.respond(response, 409, { error: 'AGENT_DISABLED' })
      return
    }
    const queryId = `q_${randomUUID()}`
    const rawSessionId = body.session_id
    if (rawSessionId !== undefined && (
      typeof rawSessionId !== 'string'
      || !/^osa_[A-Za-z0-9-]{8,120}$/u.test(rawSessionId)
    )) {
      this.respond(response, 400, { error: 'INVALID_SESSION_ID' })
      return
    }
    let route: ClientQueryRoute
    try {
      route = await this.ctx.osSessions.prepareClientQueryRoute(
        typeof rawSessionId === 'string' ? rawSessionId : undefined,
        queryId,
        text,
      )
    } catch (error: unknown) {
      if (!(error instanceof SessionRoutingUnavailable)) throw error
      this.respond(response, 503, {
        accepted: false, query_id: queryId, error: error.code,
        retryable: true, reason: error.message, routing_error: error.reason,
        delivery_status: 'not_delivered', routing: error.routing,
      })
      return
    }
    const sessionId = route.sessionId
    this.ctx.osSessions.noteClientQuerySubmitted(sessionId)
    const frame = await this.ctx.osAndroid.request(
      'client.query',
      {
        query_id: queryId,
        session_id: sessionId,
        text,
        created_at: new Date().toISOString(),
      },
      ['client.query.result'],
      { timeoutMs: 30_000 },
    ).catch((error: unknown) => {
      this.ctx.osSessions.noteClientQueryRejected(sessionId)
      throw error
    })
    if (frame.body.accepted !== true) this.ctx.osSessions.noteClientQueryRejected(sessionId)
    this.respond(response, frame.body.accepted === true ? 202 : 409, {
      ...frame.body,
      continuity_route: route.kind,
      routing: route.routing,
    })
  }

  private authorized(request: IncomingMessage): boolean {
    const value = request.headers.authorization
    return value === `Bearer ${this.token}`
  }

  private respond(
    response: ServerResponse,
    status: number,
    value: JsonObject | ClientSessionEventsResponse | ClientUserAnswersResponse | ClientDeliveriesResponse,
  ): void {
    if (response.headersSent || response.destroyed) return
    const encoded = Buffer.from(`${JSON.stringify(value)}\n`, 'utf8')
    response.writeHead(status, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': encoded.length,
      'Cache-Control': 'no-store',
    })
    response.end(encoded)
  }
}

export interface SessionEventsRequest {
  readonly sessionId: string
  readonly after: number
  readonly waitMs: number
}

export function parseSessionAnswersRequest(url: URL): { sessionId: string; after: number } {
  const match = /^\/v1\/sessions\/(osa_[A-Za-z0-9-]{8,120})\/answers$/u.exec(url.pathname)
  if (match?.[1] === undefined) throw new Error('invalid public answers path')
  if ([...url.searchParams.keys()].some(key => key !== 'after')) throw new Error('unsupported answers parameter')
  const values = url.searchParams.getAll('after')
  if (values.length !== 1) throw new Error('after must be supplied exactly once')
  return { sessionId: match[1], after: parseUnsignedInteger(values[0]!, 'after') }
}

export function parseSessionEventsRequest(url: URL): SessionEventsRequest {
  const match = /^\/v1\/sessions\/(osa_[A-Za-z0-9-]{8,120})\/events$/u.exec(url.pathname)
  if (match === null) throw new Error('path must be /v1/sessions/<valid osa_ session id>/events')
  const sessionId = match[1]
  if (sessionId === undefined) throw new Error('session id is missing')
  for (const key of url.searchParams.keys()) {
    if (key !== 'after' && key !== 'wait_ms') throw new Error(`unsupported query parameter: ${key}`)
  }
  const afterValues = url.searchParams.getAll('after')
  if (afterValues.length !== 1) throw new Error('after must be supplied exactly once')
  const after = parseUnsignedInteger(afterValues[0]!, 'after')
  const waitValues = url.searchParams.getAll('wait_ms')
  if (waitValues.length > 1) throw new Error('wait_ms may be supplied at most once')
  const waitMs = waitValues.length === 0 ? 0 : parseUnsignedInteger(waitValues[0]!, 'wait_ms')
  if (waitMs > 30_000) throw new Error('wait_ms must be at most 30000')
  return { sessionId, after, waitMs }
}

function parseUnsignedInteger(value: string, name: string): number {
  if (!/^(?:0|[1-9][0-9]*)$/u.test(value)) throw new Error(`${name} must be a non-negative integer`)
  const parsed = Number(value)
  if (!Number.isSafeInteger(parsed)) throw new Error(`${name} exceeds the safe integer range`)
  return parsed
}

export function parseDeliveriesRequest(url: URL): number {
  if (url.pathname !== '/v1/deliveries') throw new Error('invalid delivery path')
  if ([...url.searchParams.keys()].some(key => key !== 'after')) throw new Error('unsupported deliveries parameter')
  const values = url.searchParams.getAll('after')
  if (values.length > 1) throw new Error('after may be supplied at most once')
  return values.length === 0 ? 0 : parseUnsignedInteger(values[0]!, 'after')
}

async function readBody(request: IncomingMessage): Promise<JsonObject> {
  const chunks: Buffer[] = []
  let bytes = 0
  for await (const chunk of request) {
    const value = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)
    bytes += value.length
    if (bytes > 32 * 1024) throw new Error('request body exceeds 32 KiB')
    chunks.push(value)
  }
  const parsed: unknown = JSON.parse(Buffer.concat(chunks).toString('utf8'))
  if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) {
    throw new Error('request body must be a JSON object')
  }
  return parsed as JsonObject
}

function loadOrCreateToken(path: string): string {
  mkdirSync(dirname(path), { recursive: true, mode: 0o700 })
  if (!existsSync(path)) {
    writeFileSync(path, `${randomBytes(32).toString('base64url')}\n`, { flag: 'wx', mode: 0o600 })
  }
  const token = readFileSync(path, 'utf8').trim()
  if (token.length < 32 || /[\r\n]/u.test(token)) throw new Error('Agent Client token file is malformed')
  return token
}
