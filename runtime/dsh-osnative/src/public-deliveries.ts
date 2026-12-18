import { randomUUID } from 'node:crypto'
import { canonicalJson, type JsonObject } from './wire.js'

export const CLIENT_DELIVERIES_PROTOCOL = 'osnativeworld.client_deliveries.v1'

export interface ClientDeliveryEvent {
  readonly event_seq: number
  readonly session_id: string
  readonly call_id: string
  readonly receipt: JsonObject
}

export interface ClientDeliveriesResponse {
  readonly protocol: typeof CLIENT_DELIVERIES_PROTOCOL
  readonly stream_id: string
  readonly after: number
  readonly event_seq: number
  readonly earliest_event_seq: number | null
  readonly truncated: boolean
  readonly complete: boolean
  readonly events: readonly ClientDeliveryEvent[]
  readonly gaps: readonly { readonly session_id: string; readonly call_id: string; readonly reason: string }[]
}

/** Actual Android publication results. An unconfirmed submission stays unconfirmed. */
export class ClientDeliveryFeed {
  private epoch = randomUUID()
  private next = 1
  private readonly events: ClientDeliveryEvent[] = []
  private readonly sources = new Map<string, string>()
  private readonly deliveryIdentities = new Map<string, string>()
  private readonly gaps: { session_id: string; call_id: string; reason: string }[] = []

  constructor(private readonly maxEvents = 1_024) {
    if (!Number.isSafeInteger(maxEvents) || maxEvents < 1) throw new Error('maxEvents must be a positive integer')
  }

  get streamId(): string { return this.epoch }

  record(sessionId: string, callId: string, result: JsonObject): void {
    const source = canonicalJson([sessionId, callId])
    const error = isObject(result.error) ? result.error : undefined
    // Android explicitly rejected before submitting a notification.
    if (result.status === 'unavailable' && error?.code === 'NOTIFICATIONS_DISABLED') return
    const data = isObject(result.data) ? result.data : undefined
    const receipt = data !== undefined && isObject(data.delivery) ? data.delivery : undefined
    if (receipt === undefined || receipt.protocol !== 'osnativeworld.notification_delivery.v1'
      || receipt.channel !== 'android_notification' || typeof receipt.observed !== 'boolean') {
      this.addGap(sessionId, callId, 'notification_result_has_no_platform_receipt')
      return
    }
    const encoded = canonicalJson(receipt)
    if (receipt.observed === true && (typeof receipt.delivery_id !== 'string' || !receipt.delivery_id
      || typeof receipt.text !== 'string' || typeof receipt.posted_at_ms !== 'number'
      || !Number.isSafeInteger(receipt.posted_at_ms) || receipt.posted_at_ms <= 0)) {
      this.addGap(sessionId, callId, 'invalid_observed_platform_receipt')
    }
    if (receipt.observed === false && (receipt.submitted !== true || typeof receipt.submitted_at_ms !== 'number'
      || !Number.isSafeInteger(receipt.submitted_at_ms) || receipt.submitted_at_ms < 0)) {
      this.addGap(sessionId, callId, 'unlocated_platform_submission')
    }
    const previous = this.sources.get(source)
    if (previous !== undefined) {
      if (previous !== encoded) this.addGap(sessionId, callId, 'conflicting_notification_result')
      return
    }
    this.sources.set(source, encoded)
    if (typeof receipt.delivery_id === 'string') {
      const prior = this.deliveryIdentities.get(receipt.delivery_id)
      if (prior !== undefined && prior !== encoded) this.addGap(sessionId, callId, 'conflicting_delivery_identity')
      this.deliveryIdentities.set(receipt.delivery_id, encoded)
    }
    this.events.push({ event_seq: this.next++, session_id: sessionId, call_id: callId,
      receipt: JSON.parse(encoded) as JsonObject })
    if (this.events.length > this.maxEvents) this.events.shift()
  }

  read(after: number): ClientDeliveriesResponse {
    const newest = this.next - 1
    if (!Number.isSafeInteger(after) || after < 0) throw new Error('after must be a non-negative safe integer')
    if (after > newest) throw new DeliveryCursorAheadError(newest)
    const earliest = this.events[0]?.event_seq ?? null
    return { protocol: CLIENT_DELIVERIES_PROTOCOL, stream_id: this.epoch, after, event_seq: newest,
      earliest_event_seq: earliest, truncated: earliest !== null && after < earliest - 1,
      complete: this.gaps.length === 0, events: structuredClone(this.events.filter(event => event.event_seq > after)),
      gaps: structuredClone(this.gaps) }
  }

  clear(): void {
    this.events.length = 0
    this.sources.clear()
    this.deliveryIdentities.clear()
    this.gaps.length = 0
    this.next = 1
    this.epoch = randomUUID()
  }

  private addGap(sessionId: string, callId: string, reason: string): void {
    if (!this.gaps.some(gap => gap.session_id === sessionId && gap.call_id === callId && gap.reason === reason)) {
      this.gaps.push({ session_id: sessionId, call_id: callId, reason })
    }
  }
}

export class DeliveryCursorAheadError extends Error {
  constructor(readonly eventSeq: number) {
    super('after cursor is ahead of current delivery event_seq')
    this.name = 'DeliveryCursorAheadError'
  }
}

function isObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}
