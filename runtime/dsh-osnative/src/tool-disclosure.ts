import { readFile } from 'node:fs/promises'
import { surfaceAllows } from './appfunction-surface.js'
import { basename, dirname, resolve } from 'node:path'
import { Context, Service } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import type { PostToolDecision, ToolExecution, ToolExecutionResult } from '@deepseek-ai/dsh-tools'
import z from '@deepseek-ai/schemastery'
import type {} from '@deepseek-ai/dsh-skill'
import { sessionEvents } from './harness.js'
import { assertRuntimeToolsAvailable, parseRuntimeToolContract, RuntimeToolContractError } from './runtime-tool-contract.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osToolDisclosure: AppfnToolDisclosureService
  }
}

export type AppfnToolDisclosureMode = 'all' | 'skill' | 'broker'

export interface AppfnToolDisclosureConfig {
  /**
   * `all` preserves the original broad AppFunction surface. `skill` starts with
   * no direct AppFunctions and reveals only tools declared by successfully
   * loaded Skills. `broker` keeps every AppFunction behind os_search_tools/os_call.
   */
  readonly mode?: AppfnToolDisclosureMode
  /** Upper bound for unique AppFunction references accepted from one Skill contract. */
  readonly maxToolsPerSkill?: number
  /** Upper bound for one adjacent machine-readable Skill contract. */
  readonly maxContractBytes?: number
}

export const AppfnToolDisclosureConfig: z<AppfnToolDisclosureConfig> = z.object({
  mode: z.union([z.const('all'), z.const('skill'), z.const('broker')]).default('all'),
  maxToolsPerSkill: z.number().step(1).min(1).max(256).default(32),
  maxContractBytes: z.number().step(1).min(1_024).max(1024 * 1024).default(256 * 1024),
})

interface AgentDisclosureState {
  readonly agent: Agent
  readonly loadedSkills: Set<string>
  readonly allowedCapabilityIds: Set<string>
  readonly runtimeToolNames: Set<string>
  readonly skillCapabilityIds: Map<string, Set<string>>
  restrictionSignature: string
  disposeRestriction: (() => void) | undefined
  restored: boolean
}

export interface AppfnDisclosureSnapshot {
  readonly mode: AppfnToolDisclosureMode
  readonly loadedSkills: string[]
  readonly allowedCapabilityIds: string[]
  readonly visibleToolNames: string[]
  readonly hiddenToolNames: string[]
  readonly runtimeToolNames: string[]
}

/**
 * Agent-scoped progressive disclosure for bridge-projected Android AppFunctions.
 *
 * Global definitions remain registered so os_search_tools/os_call and Android's
 * broker stay authoritative. This service changes only model visibility for one
 * Agent; it grants no Android permission and introduces no new executable path.
 */
export class AppfnToolDisclosureService extends Service {
  private readonly states = new Map<string, AgentDisclosureState>()
  private readonly queues = new WeakMap<Agent, Promise<void>>()

  constructor(ctx: Context, readonly config: AppfnToolDisclosureConfig) {
    super(ctx, 'osToolDisclosure')
    ctx.on('tools/post-execute', async (exec, result, next) => {
      return await this.afterTool(exec, result, next)
    })
    ctx.on('agent/pre-step', async (payload, next) => {
      const decision = await next()
      if (decision.kind !== 'reject' && this.ctx.osSessions.owns(payload.agent)) {
        // User-explicit invocation is injected by dsh-skill in the same
        // pre-step pipeline. Inspect the composed decision, not the original
        // payload, so middleware registration order cannot hide it from us.
        const invoked = decision.messages
          .map(message => asRecord(message.source))
          .filter(source => source?.kind === 'skill-invocation' && typeof source.name === 'string')
          .map(source => source!.name as string)
        if (invoked.length > 0) {
          await this.prepare(payload.agent)
          for (const name of invoked) await this.revealSkill(payload.agent, name).catch(rethrowRuntimeContractError)
          return { ...decision, messages: decision.messages.map(message => {
            const source = asRecord(message.source)
            const guide = source?.kind === 'skill-invocation' && typeof source.name === 'string'
              ? this.toolNameGuide(payload.agent, source.name) : ''
            return guide ? { ...message, content: [...message.content, { type: 'text' as const, text: guide }] } : message
          }) }
        }
      }
      return decision
    })
    ctx.on('os-capabilities/change', () => {
      for (const state of this.states.values()) {
        if (this.ctx.agents.get(state.agent.id) !== state.agent) continue
        this.applyRestriction(state)
      }
    })
    ctx.on('session/disposed', session => {
      const state = this.states.get(String(session.id))
      state?.disposeRestriction?.()
      this.states.delete(String(session.id))
    })
    ctx.effect(() => () => {
      for (const state of this.states.values()) state.disposeRestriction?.()
      this.states.clear()
    }, 'osToolDisclosure.restrictions()')
  }

  /** Establish the initial mask and restore prior successful Skill loads on resume. */
  async prepare(agent: Agent): Promise<void> {
    await this.enqueue(agent, async () => {
      const state = this.stateFor(agent)
      if (!state.restored) {
        for (const name of successfulLoadedSkills(sessionEvents(agent.session))) {
          await this.addSkillContract(state, name).catch(rethrowRuntimeContractError)
        }
        state.restored = true
      }
      this.applyRestriction(state)
    })
  }

  /** Record one successful Skill load and reveal its declared direct AppFunctions. */
  async revealSkill(agent: Agent, name: string): Promise<void> {
    await this.enqueue(agent, async () => {
      const state = this.stateFor(agent)
      await this.addSkillContract(state, name)
      this.applyRestriction(state)
    })
  }

  /** Inspect the effective disclosure without exposing schemas or Skill bodies. */
  inspect(agent: Agent): AppfnDisclosureSnapshot {
    const state = this.stateFor(agent)
    const projected = this.ctx.osCapabilities.projectedAppFunctions()
    const visible = (this.config.mode ?? 'all') === 'all'
      ? projected
      : (this.config.mode ?? 'all') === 'broker'
        ? []
        : projected.filter(descriptor => state.allowedCapabilityIds.has(descriptor.capabilityId))
    const visibleNames = new Set(visible.map(descriptor => descriptor.toolName))
    return {
      mode: this.config.mode ?? 'all',
      loadedSkills: [...state.loadedSkills].sort(),
      allowedCapabilityIds: [...state.allowedCapabilityIds].sort(),
      visibleToolNames: [...visibleNames].sort(),
      hiddenToolNames: projected.map(descriptor => descriptor.toolName)
        .filter(name => !visibleNames.has(name)).sort(),
      runtimeToolNames: [...state.runtimeToolNames].sort(),
    }
  }

  private async afterTool(
    exec: ToolExecution,
    result: Readonly<ToolExecutionResult>,
    next: () => Promise<PostToolDecision>,
  ): Promise<PostToolDecision> {
    const decision = await next()
    if (exec.name !== 'skill' || exec.agent === undefined || !this.ctx.osSessions.owns(exec.agent)) return decision
    if (result.isError || decision.kind !== 'accept') return decision
    const row = asRecord(exec.arguments)
    const name = typeof row?.name === 'string' ? row.name : undefined
    // Product AppFunction disclosure is an optimization over the broker path.
    // A declared runtime contract additionally promises callable core tools;
    // a broken promise must be visible as a Skill error, not silent success.
    if (name !== undefined) {
      try {
        await this.revealSkill(exec.agent, name)
      } catch (error: unknown) {
        if (error instanceof RuntimeToolContractError) return {
          kind: 'block',
          feedback: [{ type: 'text', text: `Skill tool contract failed: ${error.message}` }],
        }
      }
      // A Skill whose full text is still in this Session's context is not sent again:
      // a repeated load would resend the same instructions on every later request.
      if (skillTextInContext(sessionEvents(exec.agent.session), exec.agent.session.surface.nodes, name, String(exec.callId))) {
        return { kind: 'accept', content: [{ type: 'text',
          text: `Skill "${name}" is already loaded in this Session; its full instructions are earlier in this conversation. Continue with them.` },
          ...this.toolNameContent(exec.agent, name)] }
      }
      const guide = this.toolNameContent(exec.agent, name)
      if (guide.length) return { kind: 'accept', content: [...(decision.content ?? result.content), ...guide] }
    }
    return decision
  }

  private stateFor(agent: Agent): AgentDisclosureState {
    const key = String(agent.id)
    const existing = this.states.get(key)
    if (existing?.agent === agent) return existing
    existing?.disposeRestriction?.()
    const created: AgentDisclosureState = {
      agent,
      loadedSkills: new Set(),
      allowedCapabilityIds: new Set(),
      runtimeToolNames: new Set(),
      skillCapabilityIds: new Map(),
      restrictionSignature: '',
      disposeRestriction: undefined,
      restored: false,
    }
    this.states.set(key, created)
    return created
  }

  private async addSkillContract(state: AgentDisclosureState, name: string): Promise<void> {
    const definition = await this.ctx.skills.get(name, {
      cwd: state.agent.session.header.cwd,
      scope: state.agent,
    })
    if (definition === undefined) return
    const runtimeContract = asRecord(definition.metadata?.osnative)?.['runtime-tool-contract']
    if (runtimeContract !== undefined) {
      try {
        if (typeof runtimeContract !== 'string' || basename(runtimeContract) !== runtimeContract
          || !runtimeContract.endsWith('.json') || definition.path === undefined) {
          throw new Error('runtime tool contract must be an adjacent JSON file')
        }
        const raw = await readFile(resolve(dirname(definition.path), runtimeContract))
        if (raw.byteLength > (this.config.maxContractBytes ?? 256 * 1024)) {
          throw new Error('runtime tool contract exceeds configured size')
        }
        const contract = parseRuntimeToolContract(JSON.parse(raw.toString('utf8')))
        assertRuntimeToolsAvailable(contract, name => this.ctx.tools.get(name, state.agent))
        for (const tool of contract.tools) state.runtimeToolNames.add(tool.name)
      } catch (error: unknown) {
        throw new RuntimeToolContractError(error instanceof Error ? error.message : String(error))
      }
    }
    state.loadedSkills.add(name)
    const contractName = appfunctionContractName(definition.metadata)
    if (contractName === undefined || definition.path === undefined) return
    const targets = await readCapabilityTargets(
      definition.path,
      contractName,
      this.config.maxContractBytes ?? 256 * 1024,
      this.config.maxToolsPerSkill ?? 32,
    ).catch(() => [])
    const allowed = new Set(targets.filter(target => surfaceAllows(target)))
    state.skillCapabilityIds.set(name, allowed)
    for (const target of allowed) state.allowedCapabilityIds.add(target)
  }

  /** Resolve documentation method names from the live catalog, never by guessing a hash or installing aliases. */
  private toolNameGuide(agent: Agent, skill: string): string {
    const state = this.stateFor(agent)
    const targets = state.skillCapabilityIds.get(skill)
    if (!targets?.size) return ''
    const visible = new Set(this.inspect(agent).visibleToolNames)
    const catalog = this.ctx.osCapabilities.list()
    const lines = catalog.filter(d => targets.has(d.capabilityId) && surfaceAllows(d.capabilityId))
      .sort((a, b) => a.capabilityId.localeCompare(b.capabilityId))
      .map(d => visible.has(d.toolName) && this.ctx.tools.get(d.toolName, agent)
        ? `${d.capabilityId} -> ${d.toolName}`
        : `${d.capabilityId} -> os_call with capability_id="${d.capabilityId}" and arguments={...}`)
    if (!lines.length) return ''
    return '<skill_tool_names>\nMethod names in Skill prose are labels, not callable aliases. Use the exact registered name on the right, including its suffix. These mappings come from the current capability catalog; they grant no permission. If a mapping is absent, use os_search_tools instead of inventing a name.\n' + lines.join('\n') + '\n</skill_tool_names>'
  }

  private toolNameContent(agent: Agent, skill: string): { type: 'text'; text: string }[] {
    const text = this.toolNameGuide(agent, skill)
    return text ? [{ type: 'text', text }] : []
  }

  private applyRestriction(state: AgentDisclosureState): void {
    const mode = this.config.mode ?? 'all'
    const projected = this.ctx.osCapabilities.projectedAppFunctions()
    const hidden = mode === 'all'
      ? []
      : mode === 'broker'
        ? projected.map(descriptor => descriptor.toolName)
        : projected
          .filter(descriptor => !state.allowedCapabilityIds.has(descriptor.capabilityId))
          .map(descriptor => descriptor.toolName)
    hidden.sort()
    const signature = hidden.join('\n')
    if (signature === state.restrictionSignature) return
    const nextRestriction = hidden.length === 0
      ? undefined
      : state.agent.ctx.tools.restrict({ deny: hidden })
    state.disposeRestriction?.()
    state.disposeRestriction = nextRestriction
    state.restrictionSignature = signature
  }

  private async enqueue(agent: Agent, work: () => Promise<void>): Promise<void> {
    const previous = this.queues.get(agent) ?? Promise.resolve()
    const next = previous.then(work, work)
    this.queues.set(agent, next)
    try {
      await next
    } finally {
      if (this.queues.get(agent) === next) this.queues.delete(agent)
    }
  }
}

/** Whether an earlier successful load of this Skill still has its full text on the model surface. */
export function skillTextInContext(events: readonly SessionEvent[], surface: Iterable<number>, name: string, currentCallId: string): boolean {
  const visible = new Set(surface)
  const calls = new Map<string, string>()
  for (const event of events) {
    if (event.type === 'tool/call' && event.data.name === 'skill') {
      try {
        const args = asRecord(JSON.parse(event.data.arguments))
        if (typeof args?.name === 'string') calls.set(String(event.data.callId), args.name)
      } catch { /* invalid arguments never produced a Skill body */ }
      continue
    }
    if (event.type !== 'tool/result' || !visible.has(event.seq)) continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-result' || block.isError === true) continue
      const id = String(block.toolCallId)
      if (id === currentCallId || calls.get(id) !== name) continue
      if (block.content.some(part => part.type === 'text' && part.text.includes('<skill_content'))) return true
    }
  }
  return false
}

/** Successful model calls and explicit user Skill invocations in the durable Session log. */
export function successfulLoadedSkills(events: readonly SessionEvent[]): string[] {
  const pending = new Map<string, string>()
  const loaded = new Set<string>()
  for (const event of events) {
    if (event.type === 'user/message') {
      const source = asRecord(event.data.source)
      if (source?.kind === 'skill-invocation' && typeof source.name === 'string') loaded.add(source.name)
      continue
    }
    if (event.type === 'tool/call' && event.data.name === 'skill') {
      try {
        const args: unknown = JSON.parse(event.data.arguments)
        const name = asRecord(args)?.name
        if (typeof name === 'string') pending.set(String(event.data.callId), name)
      } catch {
        // Invalid model JSON cannot have produced a successful Skill execution.
      }
      continue
    }
    if (event.type !== 'tool/result') continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-result' || block.isError === true) continue
      const name = pending.get(String(block.toolCallId))
      if (name !== undefined) loaded.add(name)
    }
  }
  return [...loaded].sort()
}

function appfunctionContractName(metadata: Readonly<Record<string, unknown>> | undefined): string | undefined {
  const osnative = asRecord(metadata?.osnative)
  const name = osnative?.['appfunction-contract']
  if (typeof name !== 'string' || name.length === 0 || basename(name) !== name || !name.endsWith('.json')) {
    return undefined
  }
  return name
}

async function readCapabilityTargets(
  skillPath: string,
  contractName: string,
  maxBytes: number,
  maxTools: number,
): Promise<string[]> {
  const contractPath = resolve(dirname(skillPath), contractName)
  if (dirname(contractPath) !== resolve(dirname(skillPath))) throw new Error('Skill contract must be adjacent')
  const raw = await readFile(contractPath)
  if (raw.byteLength > maxBytes) throw new Error('Skill contract exceeds configured size')
  const parsed: unknown = JSON.parse(raw.toString('utf8'))
  const tools = asRecord(parsed)?.tools
  if (!Array.isArray(tools) || tools.length > maxTools) throw new Error('Skill contract has an invalid tool list')
  const targets = new Set<string>()
  for (const value of tools) {
    const row = asRecord(value)
    const explicit = row?.capability_id
    const packageName = row?.package
    const functionId = row?.function_id
    const target = typeof explicit === 'string'
      ? explicit
      : typeof packageName === 'string' && typeof functionId === 'string'
        ? `${packageName}/${functionId}`
        : undefined
    if (target === undefined || target.length === 0 || target.length > 512) {
      throw new Error('Skill contract contains an invalid AppFunction reference')
    }
    targets.add(target)
  }
  if (targets.size > maxTools) throw new Error('Skill contract exceeds the unique-tool bound')
  return [...targets]
}

function asRecord(value: unknown): Record<string, unknown> | undefined {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    ? value as Record<string, unknown>
    : undefined
}

function rethrowRuntimeContractError(error: unknown): void {
  if (error instanceof RuntimeToolContractError) throw error
}
