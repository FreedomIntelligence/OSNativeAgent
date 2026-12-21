import type { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'

interface WaitingTurn {
  readonly key: string
  readonly signal: AbortSignal
  readonly resolve: () => void
  readonly reject: (error: unknown) => void
  readonly abort: () => void
}

/** FIFO ownership of the single Android UI for a complete model/tool turn. */
export class SerialDeviceTurns {
  private owner: WaitingTurn | undefined
  private readonly waiting: WaitingTurn[] = []

  async acquire(key: string, signal: AbortSignal): Promise<void> {
    signal.throwIfAborted()
    if (this.owner?.key === key) return
    await new Promise<void>((resolve, reject) => {
      const entry: WaitingTurn = {
        key, signal, resolve, reject,
        abort: () => {
          const index = this.waiting.indexOf(entry)
          if (index >= 0) this.waiting.splice(index, 1)
          signal.removeEventListener('abort', entry.abort)
          reject(signal.reason)
          // An active tool may still be unwinding cancellation. Its turn/end,
          // not the abort request, releases the phone to the next Session.
        },
      }
      signal.addEventListener('abort', entry.abort, { once: true })
      this.waiting.push(entry)
      this.advance()
    })
    signal.throwIfAborted()
  }

  release(key: string): void {
    if (this.owner?.key !== key) return
    this.owner.signal.removeEventListener('abort', this.owner.abort)
    this.owner = undefined
    this.advance()
  }

  clear(): void {
    const entries = [...this.waiting]
    if (this.owner) entries.push(this.owner)
    this.waiting.length = 0
    this.owner = undefined
    for (const entry of entries) {
      entry.signal.removeEventListener('abort', entry.abort)
      entry.reject(new Error('Android turn scheduler disposed'))
    }
  }

  private advance(): void {
    if (this.owner) return
    const entry = this.waiting.shift()
    if (!entry) return
    this.owner = entry
    entry.resolve()
  }
}

/** Serialize Android-owned agents without delaying durable ingress ACKs. */
export function installSerialDeviceTurns(ctx: Context, owns: (agent: Agent) => boolean): void {
  const turns = new SerialDeviceTurns()
  const key = (sessionId: string, turn: number) => `${sessionId}:${turn}`
  ctx.on('agent/pre-step', async ({ agent, turn, signal }, next) => {
    if (!owns(agent)) return await next()
    const owner = key(String(agent.id), turn)
    await turns.acquire(owner, signal)
    try {
      const decision = await next()
      if (decision.kind === 'reject') turns.release(owner)
      return decision
    } catch (error: unknown) {
      turns.release(owner)
      throw error
    }
  })
  ctx.on('session/event', (session, event) => {
    if (event.type === 'turn/end') turns.release(key(String(session.id), event.data.turn))
  })
  ctx.effect(() => () => turns.clear(), 'osSessions.serialDeviceTurns()')
}
