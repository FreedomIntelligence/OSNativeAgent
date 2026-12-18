import type { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { ReasoningEffortId } from '@deepseek-ai/dsh-llm'
import { SessionId, type Session, type SessionEvent } from '@deepseek-ai/dsh-session'

export interface HarnessAgentOptions {
  readonly provider: string
  readonly model: string
  readonly reasoningEffort?: ReasoningEffortId
}

export interface HarnessAgentHandle {
  readonly agent: Agent
  dispose(): Promise<void> | void
}

/**
 * The small part of an agent harness that the OS-native Session coordinator
 * needs. Keep DSH lifecycle calls behind this boundary so a harness upgrade
 * does not spread through the Android protocol and durability policy.
 */
export interface AgentHarness {
  live(sessionId: string): Agent | undefined
  roots(): readonly Agent[]
  resume(sessionId: string, options: HarnessAgentOptions): Promise<HarnessAgentHandle>
  create(
    sessionId: string,
    meta: { readonly cwd: string },
    options: HarnessAgentOptions,
  ): Promise<HarnessAgentHandle>
  flush(session: Session): Promise<void>
}

export class DshAgentHarness implements AgentHarness {
  constructor(private readonly ctx: Context) {}

  live(sessionId: string): Agent | undefined {
    return this.ctx.agents.get(SessionId(sessionId))
  }

  roots(): readonly Agent[] {
    return [...this.ctx.agents.roots()]
  }

  async resume(sessionId: string, options: HarnessAgentOptions): Promise<HarnessAgentHandle> {
    return await this.ctx.agents.resume({
      resumeSessionId: SessionId(sessionId),
      agentOptions: options,
    })
  }

  async create(
    sessionId: string,
    meta: { readonly cwd: string },
    options: HarnessAgentOptions,
  ): Promise<HarnessAgentHandle> {
    return await this.ctx.agents.create({
      sessionId: SessionId(sessionId),
      meta,
      agentOptions: options,
    })
  }

  async flush(session: Session): Promise<void> {
    await this.ctx.sessions.flush(session)
  }
}

interface CompatibleSessionEventStore {
  readonly events?: readonly SessionEvent[]
  snapshotEvents?: () => readonly SessionEvent[]
}

/**
 * DSH 0.1.1 exposes `events`; newer DSH builds expose `snapshotEvents()`.
 * Consumers use this normalized snapshot instead of binding to either shape.
 */
export function sessionEvents(session: Session): readonly SessionEvent[] {
  const store = session as unknown as CompatibleSessionEventStore
  if (typeof store.snapshotEvents === 'function') return store.snapshotEvents()
  if (Array.isArray(store.events)) return store.events
  throw new Error('agent harness Session does not expose a readable event snapshot')
}
