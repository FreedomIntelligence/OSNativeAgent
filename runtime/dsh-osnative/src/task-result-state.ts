/** Conservative receipt classification. An observed failure must never become a processed-change cursor. */
export function receiptHasFailure(value: unknown, depth = 0): boolean {
  if (depth > 16) return true // Unknown deeply nested data is not evidence of successful processing.
  if (typeof value === 'string') {
    const text = value.trim()
    if (!text.startsWith('{') && !text.startsWith('[')) return false
    try { return receiptHasFailure(JSON.parse(text), depth + 1) } catch { return false }
  }
  if (Array.isArray(value)) return value.some(item => receiptHasFailure(item, depth + 1))
  if (value === null || typeof value !== 'object') return false
  const object = value as Record<string, unknown>
  const scalars = (entry: unknown): unknown[] => Array.isArray(entry) ? entry.flat(2) : [entry]
  if (object.isError === true || scalars(object.success).includes(false)) return true
  const failed = new Set(['error', 'failed', 'failure', 'rejected', 'denied', 'timeout', 'unavailable', 'unknown'])
  if (scalars(object.status).some(status => typeof status === 'string' && failed.has(status))) return true
  if (object.error !== undefined && object.error !== null && object.error !== false && object.error !== '') return true
  // Public AppFunction business envelopes encode scalars as singleton arrays.
  if ('code' in object && 'message' in object && scalars(object.code).some(code =>
    typeof code === 'number' && code !== 0 && !(code >= 200 && code < 300))) return true
  return Object.values(object).some(item => receiptHasFailure(item, depth + 1))
}
