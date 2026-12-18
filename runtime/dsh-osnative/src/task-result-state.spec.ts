import { describe, expect, it } from 'vitest'
import { receiptHasFailure } from './task-result-state.js'

describe('successful processing requires no failed receipt', () => {
  it('recognizes transport failures, AppFunction singleton arrays and nested JSON receipts', () => {
    expect(receiptHasFailure({ isError: true })).toBe(true)
    expect(receiptHasFailure({ status: 'denied' })).toBe(true)
    expect(receiptHasFailure({ status: 'success', data: { code: [0], data: [{ success: [false], reason: ['offline'] }] } })).toBe(true)
    expect(receiptHasFailure({ content: [{ type: 'text', text: JSON.stringify({ status: 'success', data: {
      content: [{ text: JSON.stringify({ success: false }) }] } }) }] })).toBe(true)
    expect(receiptHasFailure({ code: [409], message: ['stale version'] })).toBe(true)
  })
  it('does not mistake ordinary product state or prose examples for an execution failure', () => {
    expect(receiptHasFailure({ status: 'success', data: { status: 'offline', error: null, success: [true] } })).toBe(false)
    expect(receiptHasFailure({ code: [0], message: ['ok'] })).toBe(false)
    expect(receiptHasFailure({ content: [{ text: 'Instructions: a receipt may contain "success": false.' }] })).toBe(false)
  })
})
