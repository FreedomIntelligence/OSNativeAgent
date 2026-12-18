import { appendFileSync, mkdirSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

type Row = Record<string, unknown>

/** Private, append-only training capture. Dates use the runtime host's timezone.
 * Body bytes are kept unchanged; authentication headers are never archived. */
export class ModelArchive {
  private readonly calls = new Map<string, string>()
  private warned = false

  constructor(readonly root: string) {}

  private write(action: () => void): boolean {
    try { action(); return true } catch (error) {
      // A disk failure must not change subject execution or trigger model retries.
      if (!this.warned) {
        this.warned = true
        process.stderr.write(`Model training archive write failed (${error instanceof Error ? error.name : 'unknown'}); capture may be incomplete.\n`)
      }
      return false
    }
  }

  record(row: Row): void {
    const id = String(row.call_id)
    if (row.event === 'model_call_started') {
      const date = new Date()
      const day = `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
      this.calls.set(id, join(this.root, day, id))
    }
    const path = this.calls.get(id)
    if (path === undefined) return
    this.write(() => {
      mkdirSync(path, { recursive: true, mode: 0o700 })
      appendFileSync(join(path, 'call.jsonl'), JSON.stringify({
        protocol: 'osnative.training.v1', recorded_at: new Date().toISOString(),
        timezone: Intl.DateTimeFormat().resolvedOptions().timeZone, ...row,
      }) + '\n', { mode: 0o600 })
    })
    if (row.event === 'model_call_finished') this.calls.delete(id)
  }

  async begin(base: Row, input: Parameters<typeof fetch>[0], init?: RequestInit): Promise<ArchivedAttempt | undefined> {
    const callPath = this.calls.get(String(base.call_id))
    if (callPath === undefined) return undefined
    const path = join(callPath, String(base.attempt_id))
    this.write(() => mkdirSync(path, { recursive: true, mode: 0o700 }))
    const event = (row: Row) => this.write(() => appendFileSync(join(path, 'events.jsonl'),
      JSON.stringify({ recorded_at: new Date().toISOString(), ...row }) + '\n', { mode: 0o600 }))
    event({ event: 'request_started', ...base, method: init?.method ?? (input instanceof Request ? input.method : 'GET') })
    let body: Uint8Array | undefined
    try {
      if (typeof init?.body === 'string') body = Buffer.from(init.body)
      else if (init?.body instanceof URLSearchParams) body = Buffer.from(init.body.toString())
      else if (init?.body instanceof ArrayBuffer) body = new Uint8Array(init.body)
      else if (ArrayBuffer.isView(init?.body)) body = new Uint8Array(init.body.buffer, init.body.byteOffset, init.body.byteLength)
      else if (init?.body instanceof Blob) body = new Uint8Array(await init.body.arrayBuffer())
      else if (init?.body === undefined && input instanceof Request) body = new Uint8Array(await input.clone().arrayBuffer())
    } catch { /* Report capture failure without changing the original request. */ }
    if (body === undefined) event({ event: 'request_capture_unavailable', reason: 'unsupported_or_unreadable_body' })
    let requestSaved = false
    if (body !== undefined) requestSaved = this.write(() => {
      writeFileSync(join(path, 'request.body'), body, { mode: 0o600 })
      event({ event: 'request_saved', bytes: body.byteLength })
    })
    let captureComplete = requestSaved
    let buffered: Uint8Array[] = []
    let bufferedBytes = 0
    let flushTimer: ReturnType<typeof setTimeout> | undefined
    const flush = () => {
      clearTimeout(flushTimer)
      flushTimer = undefined
      if (bufferedBytes === 0) return
      if (!this.write(() => appendFileSync(join(path, 'response.body'), Buffer.concat(buffered, bufferedBytes), { mode: 0o600 }))) captureComplete = false
      buffered = []
      bufferedBytes = 0
    }
    const append = (chunk: Uint8Array) => {
      if (bufferedBytes + chunk.byteLength > 64 * 1024) flush()
      if (chunk.byteLength >= 64 * 1024) {
        if (!this.write(() => appendFileSync(join(path, 'response.body'), chunk, { mode: 0o600 }))) captureComplete = false
        return
      }
      buffered.push(Buffer.from(chunk))
      bufferedBytes += chunk.byteLength
      if (flushTimer === undefined) {
        flushTimer = setTimeout(flush, 250)
        flushTimer.unref()
      }
    }
    return {
      failed: () => event({ event: 'transport_failed' }),
      response: (response: Response) => {
        event({ event: 'response_headers', status: response.status, content_type: response.headers.get('content-type'),
          encoding: 'fetch-decoded body bytes; SSE framing preserved when present' })
        if (!this.write(() => writeFileSync(join(path, 'response.body'), '', { mode: 0o600 }))) captureComplete = false
        if (response.body === null) {
          event({ event: 'response_complete', capture_complete: captureComplete, bytes: 0 })
          return response
        }
        const reader = response.body.getReader()
        let bytes = 0
        // Read only as the SDK consumes the body. No cloned response, background
        // drain or unbounded second stream buffer, including on cancellation.
        const body = new ReadableStream<Uint8Array>({
          async pull(controller) {
            try {
              const part = await reader.read()
              if (part.done) {
                flush()
                event({ event: 'response_complete', capture_complete: captureComplete, bytes })
                controller.close()
              } else {
                append(part.value)
                bytes += part.value.byteLength
                controller.enqueue(part.value)
              }
            } catch (error) {
              flush()
              event({ event: 'response_error', bytes })
              controller.error(error)
            }
          },
          async cancel(reason) {
            flush()
            event({ event: 'response_cancelled', bytes })
            await reader.cancel(reason)
          },
        }, { highWaterMark: 0 })
        const wrapped = new Response(body, { status: response.status, statusText: response.statusText, headers: response.headers })
        for (const key of ['url', 'redirected', 'type'] as const) {
          Object.defineProperty(wrapped, key, { value: response[key] })
        }
        return wrapped
      },
    }
  }
}

export interface ArchivedAttempt {
  failed(): void
  response(response: Response): Response
}
