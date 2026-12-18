import { randomUUID, timingSafeEqual } from 'node:crypto'
import { createServer, type Server, type Socket } from 'node:net'
import { Context, Service } from '@deepseek-ai/cordis'
import z from '@deepseek-ai/schemastery'
import {
  decodeFrame,
  DEFAULT_MAX_FRAME_BYTES,
  encodeFrame,
  makeUnsignedFrame,
  PROTOCOL,
  type JsonObject,
  type WireFrame,
} from './wire.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osAndroid: AndroidLink
  }
}

export interface LinkConfig {
  readonly bindHost?: string
  readonly port?: number
  readonly credentialEnv?: string
  readonly pairingCodeEnv?: string
  readonly runtimeInstanceId?: string
  readonly maxFrameBytes?: number
  readonly handshakeTimeoutMs?: number
  /**
   * Which actions Android confirms with the user on its trusted screen:
   * `all` (messages, calls, App actions and payments) or `payments` (only
   * money movement; the payment App and payment screens stay guarded).
   */
  readonly confirmationPolicy?: 'all' | 'payments'
}

export const LinkConfig: z<LinkConfig> = z.object({
  bindHost: z.string().default('0.0.0.0'),
  port: z.number().step(1).min(1024).max(65535).default(37437),
  credentialEnv: z.string().default('OSA_ANDROID_SECRET'),
  pairingCodeEnv: z.string().default('OSA_PAIRING_CODE'),
  runtimeInstanceId: z.string(),
  maxFrameBytes: z.number().step(1).min(4096).max(4 * 1024 * 1024)
    .default(DEFAULT_MAX_FRAME_BYTES),
  handshakeTimeoutMs: z.number().step(1).min(1_000).max(60_000).default(10_000),
  confirmationPolicy: z.union([z.const('all'), z.const('payments')]).default('all'),
})

export interface FrameFilter {
  readonly types: readonly string[]
  readonly predicate?: (frame: WireFrame) => boolean
}

export type FrameHandler = (frame: WireFrame) => void | Promise<void>

export interface SendOptions {
  readonly messageId?: string
}

export interface RequestOptions extends SendOptions {
  readonly signal?: AbortSignal
  readonly timeoutMs?: number
}

export interface WaitOptions {
  readonly signal?: AbortSignal
  readonly timeoutMs?: number
}

export class AndroidOfflineError extends Error {
  constructor(message = 'Android OS adapter is offline') {
    super(message)
    this.name = 'AndroidOfflineError'
  }
}

interface Connection {
  readonly socket: Socket
  buffer: string
  connectionId?: string
  incomingSequence: number
  outgoingSequence: number
  authenticated: boolean
  handshakeTimer?: NodeJS.Timeout
}

interface Waiter {
  readonly filter: FrameFilter
  readonly resolve: (frame: WireFrame) => void
  readonly reject: (error: unknown) => void
}

/**
 * The computer-side half of the single Android/runtime link. Android always
 * initiates the TCP connection, so neither ADB forwarding nor an on-device
 * JavaScript carrier is part of the agent path.
 */
export class AndroidLink extends Service {
  private readonly server: Server
  private readonly credential: string
  private readonly runtimeInstanceId: string
  private readonly pairingCode: string | undefined
  private readonly handlers = new Map<string, Set<FrameHandler>>()
  private readonly waiters = new Set<Waiter>()
  private readonly connections = new Set<Connection>()
  private active: Connection | undefined
  private pairingUsed = false
  private failedPairingAttempts = 0

  constructor(ctx: Context, readonly config: LinkConfig) {
    super(ctx, 'osAndroid')
    const credentialEnv = config.credentialEnv ?? 'OSA_ANDROID_SECRET'
    const credential = process.env[credentialEnv]
    if (credential === undefined || credential.length < 32) {
      throw new Error(`${credentialEnv} must contain the paired Android credential (at least 32 characters)`)
    }
    this.credential = credential
    const pairingCode = process.env[config.pairingCodeEnv ?? 'OSA_PAIRING_CODE']
    if (pairingCode !== undefined && !/^\d{8}$/u.test(pairingCode)) {
      throw new Error(`${config.pairingCodeEnv ?? 'OSA_PAIRING_CODE'} must contain exactly eight digits`)
    }
    this.pairingCode = pairingCode
    this.runtimeInstanceId = config.runtimeInstanceId ?? `runtime_${randomUUID()}`
    this.server = createServer(socket => this.accept(socket))
    this.server.on('error', error => ctx.logger.error(`Android link listener failed: ${error.message}`))
    ctx.effect(() => {
      this.server.listen(config.port ?? 37437, config.bindHost ?? '0.0.0.0', () => {
        ctx.logger.info(`Android link listening on ${config.bindHost ?? '0.0.0.0'}:${config.port ?? 37437}`)
      })
      return () => this.stop()
    }, 'osAndroid.lifecycle()')
  }

  get connected(): boolean {
    return this.active?.authenticated === true && !this.active.socket.destroyed
  }

  onFrame(type: string, handler: FrameHandler): () => void {
    const entries = this.handlers.get(type) ?? new Set<FrameHandler>()
    entries.add(handler)
    this.handlers.set(type, entries)
    return () => {
      entries.delete(handler)
      if (entries.size === 0) this.handlers.delete(type)
    }
  }

  async send(type: string, body: JsonObject, options: SendOptions = {}): Promise<string> {
    const connection = this.active
    if (connection === undefined || !connection.authenticated || connection.socket.destroyed) {
      throw new AndroidOfflineError()
    }
    return this.write(connection, type, body, options)
  }

  async request(
    type: string,
    body: JsonObject,
    responseTypes: readonly string[],
    options: RequestOptions = {},
  ): Promise<WireFrame> {
    const messageId = options.messageId ?? `msg_${randomUUID()}`
    const response = this.waitFor({
      types: responseTypes,
      predicate: frame => frame.body.request_message_id === messageId,
    }, options)
    try {
      await this.send(type, body, { messageId })
      return await response
    } catch (error: unknown) {
      void response.catch(() => undefined)
      throw error
    }
  }

  waitFor(filter: FrameFilter, options: WaitOptions = {}): Promise<WireFrame> {
    const timeoutMs = options.timeoutMs ?? 30_000
    return new Promise<WireFrame>((resolve, reject) => {
      if (options.signal?.aborted) {
        reject(options.signal.reason ?? new Error('operation aborted'))
        return
      }
      let timer: NodeJS.Timeout | undefined
      const onAbort = () => settleReject(options.signal?.reason ?? new Error('operation aborted'))
      const cleanup = () => {
        if (timer !== undefined) clearTimeout(timer)
        options.signal?.removeEventListener('abort', onAbort)
        this.waiters.delete(waiter)
      }
      const settleReject = (error: unknown) => {
        cleanup()
        reject(error)
      }
      const waiter: Waiter = {
        filter,
        resolve: frame => {
          cleanup()
          resolve(frame)
        },
        reject: settleReject,
      }
      this.waiters.add(waiter)
      options.signal?.addEventListener('abort', onAbort, { once: true })
      timer = setTimeout(() => settleReject(new Error(`timed out waiting for ${filter.types.join('|')}`)), timeoutMs)
      timer.unref()
    })
  }

  private accept(socket: Socket): void {
    socket.setEncoding('utf8')
    socket.setKeepAlive(true, 15_000)
    socket.setNoDelay(true)
    const connection: Connection = {
      socket,
      buffer: '',
      incomingSequence: 0,
      outgoingSequence: 0,
      authenticated: false,
    }
    this.connections.add(connection)
    connection.handshakeTimer = setTimeout(() => {
      if (!connection.authenticated) socket.destroy(new Error('Android hello timed out'))
    }, this.config.handshakeTimeoutMs ?? 10_000)
    connection.handshakeTimer.unref()
    socket.on('data', chunk => this.consume(connection, String(chunk)))
    socket.on('error', error => {
      if (connection.authenticated) this.ctx.logger.warn(`Android link closed after socket error: ${error.message}`)
    })
    socket.on('close', () => this.closed(connection))
  }

  private consume(connection: Connection, chunk: string): void {
    connection.buffer += chunk
    const maxBytes = this.config.maxFrameBytes ?? DEFAULT_MAX_FRAME_BYTES
    if (Buffer.byteLength(connection.buffer, 'utf8') > maxBytes * 2) {
      connection.socket.destroy(new Error('Android input buffer exceeded limit'))
      return
    }
    while (true) {
      const newline = connection.buffer.indexOf('\n')
      if (newline < 0) return
      const line = connection.buffer.slice(0, newline)
      connection.buffer = connection.buffer.slice(newline + 1)
      if (line.length === 0) continue
      try {
        if (!connection.authenticated && this.tryPair(connection, line)) return
        const frame = decodeFrame(line, {
          credential: this.credential,
          lastSequence: connection.incomingSequence,
          maxBytes,
          ...(connection.connectionId === undefined
            ? {}
            : { expectedConnectionId: connection.connectionId }),
        })
        if (!connection.authenticated) {
          this.handshake(connection, frame)
          continue
        }
        connection.incomingSequence = frame.seq
        this.dispatch(frame)
      } catch (error: unknown) {
        const detail = error instanceof Error ? error.message : String(error)
        this.ctx.logger.warn(`rejecting Android frame: ${detail}`)
        const claimedType = /"type":"([A-Za-z0-9._-]{1,64})"/u.exec(line)?.[1] ?? 'unknown'
        // The headless DSH profile can suppress framework logger output. Keep a
        // bounded transport diagnostic in the runtime stderr log; it contains
        // neither the frame nor either credential.
        process.stderr.write(
          `[osnative-link] rejecting Android frame: ${detail.slice(0, 200)}`
          + `; type=${claimedType}; bytes=${Buffer.byteLength(line, 'utf8')}\n`,
        )
        connection.socket.destroy()
        return
      }
    }
  }

  private tryPair(connection: Connection, line: string): boolean {
    let candidate: unknown
    try {
      candidate = JSON.parse(line)
    } catch {
      return false
    }
    if (!isPlainObject(candidate) || candidate.protocol !== 'osa-pair/1' || candidate.type !== 'pair.request') {
      return false
    }
    const messageId = typeof candidate.message_id === 'string' ? candidate.message_id : ''
    const supplied = typeof candidate.code === 'string' ? candidate.code : ''
    const allowed = this.pairingCode !== undefined
      && !this.pairingUsed
      && this.failedPairingAttempts < 5
      && safeEqual(supplied, this.pairingCode)
    if (!allowed) this.failedPairingAttempts += 1
    const response = allowed
      ? {
          protocol: 'osa-pair/1',
          type: 'pair.accepted',
          request_message_id: messageId,
          credential: this.credential,
        }
      : {
          protocol: 'osa-pair/1',
          type: 'pair.rejected',
          request_message_id: messageId,
          reason: 'INVALID_OR_EXPIRED_CODE',
        }
    if (allowed) this.pairingUsed = true
    if (connection.handshakeTimer !== undefined) clearTimeout(connection.handshakeTimer)
    connection.socket.end(`${JSON.stringify(response)}\n`)
    return true
  }

  private handshake(connection: Connection, frame: WireFrame): void {
    if (frame.type !== 'hello' || frame.seq !== 1) throw new Error('first Android frame must be hello sequence 1')
    connection.connectionId = frame.connection_id
    connection.incomingSequence = frame.seq
    connection.authenticated = true
    if (connection.handshakeTimer !== undefined) clearTimeout(connection.handshakeTimer)
    const previous = this.active
    this.active = connection
    if (previous !== undefined && previous !== connection) previous.socket.destroy()
    this.write(connection, 'hello.accept', {
      request_message_id: frame.message_id,
      runtime_instance_id: this.runtimeInstanceId,
      protocol: PROTOCOL,
      confirmation_policy: this.config.confirmationPolicy ?? 'all',
    }, {})
    this.ctx.logger.info('Android OS adapter connected')
    this.dispatch(frame)
  }

  private dispatch(frame: WireFrame): void {
    for (const waiter of [...this.waiters]) {
      if (!waiter.filter.types.includes(frame.type)) continue
      if (waiter.filter.predicate !== undefined && !waiter.filter.predicate(frame)) continue
      waiter.resolve(frame)
    }
    for (const handler of this.handlers.get(frame.type) ?? []) {
      void Promise.resolve(handler(frame)).catch((error: unknown) => {
        this.ctx.logger.warn(`Android ${frame.type} handler failed: ${error instanceof Error ? error.message : String(error)}`)
      })
    }
    if (frame.type === 'ping') {
      void this.send('pong', { request_message_id: frame.message_id }).catch(() => undefined)
    }
  }

  private write(connection: Connection, type: string, body: JsonObject, options: SendOptions): string {
    if (connection.connectionId === undefined || connection.socket.destroyed) throw new AndroidOfflineError()
    const frame = makeUnsignedFrame({
      connectionId: connection.connectionId,
      sequence: ++connection.outgoingSequence,
      type,
      body,
      ...(options.messageId === undefined ? {} : { messageId: options.messageId }),
    })
    connection.socket.write(`${encodeFrame(frame, this.credential, this.config.maxFrameBytes)}\n`)
    return frame.message_id
  }

  private closed(connection: Connection): void {
    if (connection.handshakeTimer !== undefined) clearTimeout(connection.handshakeTimer)
    this.connections.delete(connection)
    if (this.active !== connection) return
    this.active = undefined
    for (const waiter of [...this.waiters]) waiter.reject(new AndroidOfflineError('Android OS adapter disconnected'))
    this.ctx.logger.info('Android OS adapter disconnected')
  }

  private stop(): void {
    this.active = undefined
    for (const waiter of [...this.waiters]) waiter.reject(new AndroidOfflineError('Android link stopped'))
    for (const connection of this.connections) connection.socket.destroy()
    this.connections.clear()
    this.server.close()
  }
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function safeEqual(left: string, right: string): boolean {
  const leftBytes = Buffer.from(left, 'utf8')
  const rightBytes = Buffer.from(right, 'utf8')
  return leftBytes.length === rightBytes.length && timingSafeEqual(leftBytes, rightBytes)
}

