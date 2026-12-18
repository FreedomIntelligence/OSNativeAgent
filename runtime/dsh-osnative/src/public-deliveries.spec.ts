import { describe, expect, it } from 'vitest'
import { ClientDeliveryFeed, DeliveryCursorAheadError } from './public-deliveries.js'
import type { JsonObject } from './wire.js'

const proof = (id = 'notification:1', text = '航班已取消'): JsonObject => ({
  protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification',
  submitted: true, submitted_at_ms: 90, observed: true, delivery_id: id, text, posted_at_ms: 100,
})
const result = (receipt: JsonObject): JsonObject => ({ status: 'success', data: { delivery: receipt } })

describe('ClientDeliveryFeed', () => {
  it('records actual Android proof unchanged and a repeated real message remains a distinct delivery', () => {
    const feed = new ClientDeliveryFeed()
    feed.record('session', 'call1', result(proof()))
    feed.record('session', 'call1', result(proof()))
    feed.record('session', 'call2', result(proof('notification:2')))
    expect(feed.read(0)).toMatchObject({ complete: true, truncated: false, event_seq: 2,
      events: [{ event_seq: 1, session_id: 'session', call_id: 'call1', receipt: proof() },
        { event_seq: 2, session_id: 'session', call_id: 'call2', receipt: proof('notification:2') }] })
    const copy = feed.read(0)
    copy.events[0]!.receipt.text = 'Caller cannot rewrite producer history'
    expect(feed.read(0).events[0]!.receipt.text).toBe('航班已取消')
  })

  it('preserves unconfirmed submitted receipts without manufacturing delivered text or time', () => {
    const feed = new ClientDeliveryFeed()
    const receipt = { protocol: 'osnativeworld.notification_delivery.v1', channel: 'android_notification',
      submitted: true, submitted_at_ms: 90, observed: false }
    feed.record('session', 'call', { status: 'unavailable', data: { delivery: receipt },
      error: { code: 'NOTIFICATION_DELIVERY_UNCONFIRMED' } })
    expect(feed.read(0)).toMatchObject({ complete: true, event_seq: 1, events: [{ receipt }] })
    expect(feed.read(0).events[0]!.receipt).not.toHaveProperty('posted_at_ms')
    expect(feed.read(0).events[0]!.receipt).not.toHaveProperty('text')
  })

  it('distinguishes complete empty history, known rejection, missing proof and conflicting replay', () => {
    const feed = new ClientDeliveryFeed()
    expect(feed.read(0)).toMatchObject({ complete: true, events: [], event_seq: 0 })
    feed.record('session', 'disabled', { status: 'unavailable', error: { code: 'NOTIFICATIONS_DISABLED' } })
    expect(feed.read(0)).toMatchObject({ complete: true, events: [] })
    feed.record('session', 'missing', { status: 'failed', error: { code: 'TIMEOUT' } })
    expect(feed.read(0)).toMatchObject({ complete: false, events: [], gaps: [{ call_id: 'missing' }] })
    feed.clear()
    feed.record('session', 'call', result(proof()))
    feed.record('session', 'call', result(proof('notification:1', 'Conflicting text')))
    expect(feed.read(0)).toMatchObject({ complete: false, event_seq: 1, gaps: [{ reason: 'conflicting_notification_result' }] })
  })

  it('reports cursor gaps and fresh epochs while retaining old source replay identities', () => {
    const feed = new ClientDeliveryFeed(1)
    feed.record('session', 'old', result(proof('old')))
    feed.record('session', 'new', result(proof('new')))
    feed.record('session', 'old', result(proof('old')))
    expect(feed.read(0)).toMatchObject({ truncated: true, event_seq: 2 })
    expect(feed.read(1)).toMatchObject({ truncated: false, events: [{ call_id: 'new' }] })
    expect(() => feed.read(3)).toThrow(DeliveryCursorAheadError)
    const previous = feed.streamId
    feed.clear()
    expect(feed.streamId).not.toBe(previous)
    expect(feed.read(0)).toMatchObject({ complete: true, events: [], event_seq: 0 })
  })
})
