/** Cross-worker request gating, held until stream completion/cancellation. */
export async function limitedFetch(fetcher: typeof fetch, input: Parameters<typeof fetch>[0], init?: RequestInit): Promise<Response> {
  const endpoint = process.env.OSA_RATE_LIMIT_URL
  if (!endpoint) return fetcher(input, init)
  const url = new URL(endpoint)
  if (url.protocol !== 'http:' || url.hostname !== '127.0.0.1' || url.username || url.password || url.search || url.hash || url.pathname !== '/') {
    throw new Error('Request gate must be a loopback HTTP origin')
  }
  const signal = init?.signal ?? (input instanceof Request ? input.signal : undefined)
  const post = async (operation: string, lease?: string): Promise<{ lease?: string; wait_ms?: number }> => {
    const response = await fetcher(`${endpoint.replace(/\/$/u, '')}/${operation}`, {
      method: 'POST', headers: { Authorization: `Bearer ${process.env.OSA_RATE_LIMIT_TOKEN ?? ''}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ lease }), signal: AbortSignal.timeout(5000),
    })
    if (!response.ok) throw new Error('Request gate rejected a reservation')
    return response.json() as Promise<{ lease?: string; wait_ms?: number }>
  }
  let lease: string | undefined
  while (lease === undefined) {
    signal?.throwIfAborted()
    const result = await post('acquire')
    lease = result.lease
    if (lease === undefined) await new Promise<void>((resolve, reject) => {
      const abort = (): void => { clearTimeout(timer); signal?.removeEventListener('abort', abort); reject(signal?.reason) }
      const timer = setTimeout(() => { signal?.removeEventListener('abort', abort); resolve() }, Math.max(10, Math.min(1000, result.wait_ms ?? 100)))
      signal?.addEventListener('abort', abort, { once: true })
      if (signal?.aborted) abort()
    })
  }
  const heartbeat = setInterval(() => { void post('renew', lease).catch(() => {}) }, 20000)
  heartbeat.unref()
  let released = false
  const release = async (): Promise<void> => {
    if (released) return
    released = true
    clearInterval(heartbeat)
    await post('release', lease).catch(() => {})
  }
  try {
    signal?.throwIfAborted()
    const response = await fetcher(input, init)
    if (response.body === null) { await release(); return response }
    const reader = response.body.getReader()
    const stream = new ReadableStream<Uint8Array>({
      async pull(controller) {
        try {
          const part = await reader.read()
          if (part.done) { await release(); controller.close() }
          else controller.enqueue(part.value)
        } catch (error) { await release(); controller.error(error) }
      },
      async cancel(reason) { try { await reader.cancel(reason) } finally { await release() } },
    }, { highWaterMark: 0 })
    const wrapped = new Response(stream, { status: response.status, statusText: response.statusText, headers: response.headers })
    for (const key of ['url', 'redirected', 'type'] as const) Object.defineProperty(wrapped, key, { value: response[key] })
    return wrapped
  } catch (error) { await release(); throw error }
}
