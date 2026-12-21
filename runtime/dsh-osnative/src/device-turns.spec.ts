import { describe, expect, it } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import { installSerialDeviceTurns, SerialDeviceTurns } from './device-turns.js'

describe('SerialDeviceTurns', () => {
  it('keeps one Session through multiple steps and grants different Sessions FIFO', async () => {
    const turns = new SerialDeviceTurns()
    const signal = new AbortController().signal
    const entered: string[] = []
    await turns.acquire('a:1', signal)
    const b = turns.acquire('b:1', signal).then(() => entered.push('b'))
    const c = turns.acquire('c:1', signal).then(() => entered.push('c'))
    await turns.acquire('a:1', signal)
    turns.release('a:0')
    await Promise.resolve()
    expect(entered).toEqual([])
    turns.release('a:1')
    await b
    expect(entered).toEqual(['b'])
    turns.release('b:1')
    await c
    expect(entered).toEqual(['b', 'c'])
    turns.release('c:1')
    await turns.acquire('a:2', signal)
    turns.release('a:2')
  })

  it('removes an aborted queued turn without blocking the following Session', async () => {
    const turns = new SerialDeviceTurns()
    const a = new AbortController(), b = new AbortController(), c = new AbortController()
    await turns.acquire('a:1', a.signal)
    const waiting = turns.acquire('b:1', b.signal)
    const rejected = expect(waiting).rejects.toThrow('cancel queued')
    const next = turns.acquire('c:1', c.signal)
    b.abort(new Error('cancel queued'))
    await rejected
    turns.release('a:1')
    await next
    turns.release('c:1')
  })

  it('keeps an aborted owner until its tool turn actually ends', async () => {
    const turns = new SerialDeviceTurns()
    const a = new AbortController(), b = new AbortController()
    await turns.acquire('a:1', a.signal)
    let entered = false
    const next = turns.acquire('b:1', b.signal).then(() => { entered = true })
    a.abort()
    await Promise.resolve()
    expect(entered).toBe(false)
    turns.release('a:1')
    await next
    turns.release('b:1')
  })

  it('rejects a pre-aborted turn and can be reused after clearing pending work', async () => {
    const turns = new SerialDeviceTurns()
    const cancelled = new AbortController()
    cancelled.abort(new Error('already cancelled'))
    await expect(turns.acquire('a:1', cancelled.signal)).rejects.toThrow('already cancelled')
    const signal = new AbortController().signal
    await turns.acquire('a:2', signal)
    const pending = expect(turns.acquire('b:1', signal)).rejects.toThrow('scheduler disposed')
    turns.clear()
    await pending
    await turns.acquire('c:1', signal)
    turns.release('c:1')
  })
})

describe('Android turn lifecycle integration', () => {
  it('holds ownership across steps, releases on durable turn/end, and leaves other agents alone', async () => {
    const ctx = new Context()
    installSerialDeviceTurns(ctx, agent => String(agent.id).startsWith('osa_'))
    const entered: string[] = []
    const step = (id: string, turn: number, stepNumber: number) => ctx.waterfall(ctx as never, 'agent/pre-step', {
      agent: { id } as unknown as Agent, messages: [], turn, step: stepNumber,
      signal: new AbortController().signal,
    }, async () => {
      entered.push(`${id}:${turn}:${stepNumber}`)
      return { kind: 'enter' as const, messages: [] }
    })
    const end = (id: string, turn: number) => ctx.emit('session/event',
      { id } as unknown as Session,
      { type: 'turn/end', data: { turn, reason: { kind: 'completed' } } } as SessionEvent)
    await step('osa_a', 1, 1)
    const b = step('osa_b', 1, 1)
    await step('osa_a', 1, 2)
    await step('reference_user', 1, 1)
    expect(entered).toEqual(['osa_a:1:1', 'osa_a:1:2', 'reference_user:1:1'])
    end('osa_a', 1)
    await b
    expect(entered.at(-1)).toBe('osa_b:1:1')
    end('osa_b', 1)
    await step('osa_a', 2, 1)
    end('osa_a', 2)
  })

  it('does not strand other Sessions if the downstream pre-step rejects', async () => {
    const ctx = new Context()
    installSerialDeviceTurns(ctx, () => true)
    const signal = new AbortController().signal
    const payload = (id: string) => ({ agent: { id } as unknown as Agent, messages: [], turn: 1, step: 1, signal })
    await expect(ctx.waterfall(ctx as never, 'agent/pre-step', payload('a'), async () => {
      throw new Error('downstream failure')
    })).rejects.toThrow('downstream failure')
    const result = await ctx.waterfall(ctx as never, 'agent/pre-step', payload('b'), async () => ({
      kind: 'enter' as const, messages: [],
    }))
    expect(result.kind).toBe('enter')
  })
})
