import { afterEach, describe, expect, it, vi } from 'vitest'
import { limitedFetch } from './request-limit.js'

afterEach(() => { vi.unstubAllEnvs(); vi.restoreAllMocks() })

function gated(provider: () => Promise<Response>, reservation?: () => Response) {
  vi.stubEnv('OSA_RATE_LIMIT_URL', 'http://127.0.0.1:39100')
  vi.stubEnv('OSA_RATE_LIMIT_TOKEN', 'fixture-token')
  const events: string[] = []
  const fetcher = vi.fn(async (input: Parameters<typeof fetch>[0], init?: RequestInit) => {
    const url = String(input)
    const operation = url.split('/').at(-1)!
    if (url.startsWith('http://127.0.0.1:39100/')) {
      events.push(operation)
      expect(init?.headers).toMatchObject({ Authorization: 'Bearer fixture-token' })
      if (operation === 'acquire') return reservation?.() ?? Response.json({ lease: 'lease' })
      expect(JSON.parse(String(init?.body))).toEqual({ lease: 'lease' })
      return Response.json({ ok: true })
    }
    events.push('provider')
    return provider()
  }) as unknown as typeof fetch
  return { fetcher, events }
}

describe('cross worker model request gate', () => {
  it('reserves every retry and holds concurrency through complete body consumption', async () => {
    const { fetcher, events } = gated(async () => new Response('model answer'))
    const first = await limitedFetch(fetcher, 'https://model.invalid/v1/chat/completions')
    expect(events).toEqual(['acquire', 'provider'])
    expect(await first.text()).toBe('model answer')
    expect(events).toEqual(['acquire', 'provider', 'release'])
    const retry = await limitedFetch(fetcher, 'https://model.invalid/v1/chat/completions')
    await retry.text()
    expect(events).toEqual(['acquire', 'provider', 'release', 'acquire', 'provider', 'release'])
  })

  it('does not drain unread provider bytes and releases on cancellation', async () => {
    let pulls = 0, cancelled = false
    const { fetcher, events } = gated(async () => new Response(new ReadableStream({
      pull(controller) { pulls++; controller.enqueue(new TextEncoder().encode('chunk')) },
      cancel() { cancelled = true },
    }, { highWaterMark: 0 })))
    const response = await limitedFetch(fetcher, 'https://model.invalid')
    expect(pulls).toBe(0)
    const reader = response.body!.getReader()
    await reader.read()
    await reader.cancel()
    expect(pulls).toBe(1)
    expect(cancelled).toBe(true)
    expect(events).toEqual(['acquire', 'provider', 'release'])
  })

  it('releases when transport or body consumption fails', async () => {
    const transport = gated(async () => { throw new Error('transport failed') })
    await expect(limitedFetch(transport.fetcher, 'https://model.invalid')).rejects.toThrow('transport failed')
    expect(transport.events).toEqual(['acquire', 'provider', 'release'])
    const body = gated(async () => new Response(new ReadableStream({ pull(controller) { controller.error(new Error('stream failed')) } })))
    await expect((await limitedFetch(body.fetcher, 'https://model.invalid')).text()).rejects.toThrow('stream failed')
    expect(body.events).toEqual(['acquire', 'provider', 'release'])
  })

  it('fails closed when the gate rejects and cancels queued reservations', async () => {
    const rejected = gated(async () => new Response('unused'), () => new Response(null, { status: 403 }))
    await expect(limitedFetch(rejected.fetcher, 'https://model.invalid')).rejects.toThrow('rejected')
    expect(rejected.events).toEqual(['acquire'])
    const controller = new AbortController()
    const waiting = gated(async () => new Response('unused'), () => {
      controller.abort(new Error('cancelled while waiting'))
      return Response.json({ wait_ms: 1000 })
    })
    await expect(limitedFetch(waiting.fetcher, 'https://model.invalid', { signal: controller.signal })).rejects.toThrow('cancelled while waiting')
    expect(waiting.events).toEqual(['acquire'])
  })

  it('releases a reservation acquired concurrently with cancellation', async () => {
    const controller = new AbortController()
    const { fetcher, events } = gated(async () => new Response('unused'), () => {
      controller.abort(new Error('cancelled after acquire'))
      return Response.json({ lease: 'lease' })
    })
    await expect(limitedFetch(fetcher, 'https://model.invalid', { signal: controller.signal })).rejects.toThrow('cancelled after acquire')
    expect(events).toEqual(['acquire', 'release'])
  })
})
