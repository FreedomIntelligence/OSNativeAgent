import { createHmac, randomUUID, timingSafeEqual } from 'node:crypto'

export const PROTOCOL = 'osa-runtime/1' as const
export const DEFAULT_MAX_FRAME_BYTES = 512 * 1024

export type JsonPrimitive = string | number | boolean | null
export type JsonValue = JsonPrimitive | JsonValue[] | { [key: string]: JsonValue }
export type JsonObject = { [key: string]: JsonValue }

export interface WireFrame {
  readonly protocol: typeof PROTOCOL
  readonly message_id: string
  readonly connection_id: string
  readonly seq: number
  readonly type: string
  readonly body: JsonObject
  readonly auth: string
}

export type UnsignedWireFrame = Omit<WireFrame, 'auth'>

export class ProtocolError extends Error {
  constructor(message: string, readonly code: string) {
    super(message)
    this.name = 'ProtocolError'
  }
}

export function canonicalJson(value: JsonValue): string {
  if (value === null || typeof value === 'boolean' || typeof value === 'string') {
    return JSON.stringify(value)
  }
  if (typeof value === 'number') {
    if (!Number.isFinite(value)) throw new ProtocolError('non-finite JSON number', 'BAD_JSON')
    return JSON.stringify(value)
  }
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`
  return `{${Object.keys(value).sort().map(key =>
    `${JSON.stringify(key)}:${canonicalJson(value[key]!)}`).join(',')}}`
}

export function signFrame(frame: UnsignedWireFrame, credential: string): string {
  return createHmac('sha256', credential)
    .update(canonicalJson(frame as unknown as JsonValue), 'utf8')
    .digest('base64url')
}

export function encodeFrame(
  frame: UnsignedWireFrame,
  credential: string,
  maxBytes = DEFAULT_MAX_FRAME_BYTES,
): string {
  validateUnsignedFrame(frame)
  const encoded = JSON.stringify({ ...frame, auth: signFrame(frame, credential) } satisfies WireFrame)
  if (Buffer.byteLength(encoded, 'utf8') > maxBytes) {
    throw new ProtocolError(`frame exceeds ${maxBytes} bytes`, 'FRAME_TOO_LARGE')
  }
  return encoded
}

export interface DecodeOptions {
  readonly credential: string
  readonly expectedConnectionId?: string
  readonly lastSequence?: number
  readonly maxBytes?: number
}

export function decodeFrame(encoded: string, options: DecodeOptions): WireFrame {
  const maxBytes = options.maxBytes ?? DEFAULT_MAX_FRAME_BYTES
  if (Buffer.byteLength(encoded, 'utf8') > maxBytes) {
    throw new ProtocolError(`frame exceeds ${maxBytes} bytes`, 'FRAME_TOO_LARGE')
  }
  let candidate: unknown
  try {
    candidate = JSON.parse(encoded)
  } catch (error: unknown) {
    throw new ProtocolError(`invalid JSON frame: ${String(error)}`, 'BAD_JSON')
  }
  if (!isRecord(candidate)) throw new ProtocolError('frame must be an object', 'BAD_FRAME')
  const unsigned = {
    protocol: candidate.protocol,
    message_id: candidate.message_id,
    connection_id: candidate.connection_id,
    seq: candidate.seq,
    type: candidate.type,
    body: candidate.body,
  }
  validateUnsignedFrame(unsigned)
  if (typeof candidate.auth !== 'string') throw new ProtocolError('missing frame auth', 'BAD_AUTH')
  const expected = Buffer.from(signFrame(unsigned, options.credential), 'utf8')
  const actual = Buffer.from(candidate.auth, 'utf8')
  if (expected.length !== actual.length || !timingSafeEqual(expected, actual)) {
    throw new ProtocolError('invalid frame auth', 'BAD_AUTH')
  }
  if (options.expectedConnectionId !== undefined
    && unsigned.connection_id !== options.expectedConnectionId) {
    throw new ProtocolError('connection id mismatch', 'WRONG_CONNECTION')
  }
  if (options.lastSequence !== undefined && unsigned.seq <= options.lastSequence) {
    throw new ProtocolError('replayed or out-of-order sequence', 'REPLAYED_SEQUENCE')
  }
  return { ...unsigned, auth: candidate.auth }
}

export function makeUnsignedFrame(input: {
  readonly connectionId: string
  readonly sequence: number
  readonly type: string
  readonly body?: JsonObject
  readonly messageId?: string
}): UnsignedWireFrame {
  return {
    protocol: PROTOCOL,
    message_id: input.messageId ?? `msg_${randomUUID()}`,
    connection_id: input.connectionId,
    seq: input.sequence,
    type: input.type,
    body: input.body ?? {},
  }
}

function validateUnsignedFrame(candidate: unknown): asserts candidate is UnsignedWireFrame {
  if (!isRecord(candidate)) throw new ProtocolError('frame must be an object', 'BAD_FRAME')
  if (candidate.protocol !== PROTOCOL) throw new ProtocolError('unsupported protocol', 'BAD_PROTOCOL')
  for (const field of ['message_id', 'connection_id', 'type'] as const) {
    if (typeof candidate[field] !== 'string' || candidate[field].length === 0) {
      throw new ProtocolError(`invalid ${field}`, 'BAD_FRAME')
    }
  }
  if (!Number.isSafeInteger(candidate.seq) || (candidate.seq as number) <= 0) {
    throw new ProtocolError('invalid sequence', 'BAD_SEQUENCE')
  }
  if (!isJsonObject(candidate.body)) throw new ProtocolError('body must be a JSON object', 'BAD_BODY')
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

export function isJsonValue(value: unknown): value is JsonValue {
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return true
  if (typeof value === 'number') return Number.isFinite(value)
  if (Array.isArray(value)) return value.every(isJsonValue)
  return isRecord(value) && Object.values(value).every(isJsonValue)
}

export function isJsonObject(value: unknown): value is JsonObject {
  return isRecord(value) && Object.values(value).every(isJsonValue)
}
