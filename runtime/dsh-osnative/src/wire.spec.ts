import { describe, expect, it } from 'vitest'
import { decodeFrame, encodeFrame, makeUnsignedFrame, ProtocolError } from './wire.js'

const credential = 'a'.repeat(48)

describe('OS-native runtime wire', () => {
  it('round trips an authenticated frame', () => {
    const frame = makeUnsignedFrame({
      connectionId: 'conn-1',
      sequence: 1,
      type: 'query',
      body: { text: 'hello' },
    })
    expect(decodeFrame(encodeFrame(frame, credential), {
      credential,
      expectedConnectionId: 'conn-1',
      lastSequence: 0,
    }).body).toEqual({ text: 'hello' })
    expect(Object.keys(frame).sort()).toEqual([
      'body', 'connection_id', 'message_id', 'protocol', 'seq', 'type',
    ])
  })

  it('rejects tampering and replay', () => {
    const frame = makeUnsignedFrame({
      connectionId: 'conn-1', sequence: 1, type: 'query',
    })
    const encoded = encodeFrame(frame, credential)
    const tampered = encoded.replace('"query"', '"event"')
    expect(() => decodeFrame(tampered, { credential })).toThrow(ProtocolError)
    expect(() => decodeFrame(encoded, { credential, lastSequence: 1 })).toThrow('replayed')
  })
})
