import { createHash, randomUUID } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync, renameSync, openSync, fsyncSync, closeSync } from 'node:fs'
import { dirname } from 'node:path'
import type { Context } from '@deepseek-ai/cordis'
import type { Agent } from '@deepseek-ai/dsh-agent'
import { canonicalJson, type JsonObject, type JsonValue } from './wire.js'

export type ActivationMode = 'standard' | 'rolling'
export function activationMode(value: unknown = process.env.OSA_ACTIVATION_MODE ?? 'standard'): ActivationMode {
  if (value !== 'standard' && value !== 'rolling') throw new Error('OSA_ACTIVATION_MODE must be standard or rolling')
  return value
}

export interface RollingPollSpec {
  capability_id: string
  arguments: JsonObject
  interval_ms: number
  state_paths?: string[]
}
interface PollGroup {
  session_id: string; task_ids: string[]; spec: RollingPollSpec; baseline: string
  warmups: number; epoch: number
}
interface PollBinding { group: string; registration: JsonObject }
interface PollState {
  schema_version: 1
  groups: Record<string, PollGroup>
  monitors: Record<string, PollBinding>
  outcomes: Record<string, JsonObject>
  epochs: Record<string, number>
}
export interface RollingPollDecision {
  suppress: boolean
  reason: string
  details: JsonObject
}

/** Explicit, model-planned read-only polling. Ordinary checkpoints are untouched. */
export class RollingPollStore {
  private state: PollState
  private generation = 0
  private controller = new AbortController()
  get signal(): AbortSignal { return this.controller.signal }
  constructor(private readonly path: string, readonly mode: ActivationMode = 'standard') {
    this.state = existsSync(path) ? JSON.parse(readFileSync(path, 'utf8')) : {
      schema_version: 1, groups: {}, monitors: {}, outcomes: {}, epochs: {},
    }
    if (this.state.schema_version !== 1 || !object(this.state.groups) || !object(this.state.monitors)
      || !object(this.state.outcomes) || !object(this.state.epochs)) throw new Error('Invalid rolling poll state')
  }

  spec(args: JsonObject): RollingPollSpec | undefined {
    if (args.rolling_poll === undefined) return
    if (this.mode !== 'rolling') throw new Error('rolling_poll requires activation mode rolling')
    if (args.source !== 'time' || args.event_type !== 'deadline_reached') throw new Error('rolling_poll requires a time/deadline_reached monitor')
    const value = args.rolling_poll
    if (!object(value) || typeof value.capability_id !== 'string' || !value.capability_id || !object(value.arguments)
      || typeof value.interval_ms !== 'number' || !Number.isSafeInteger(value.interval_ms)
      || value.interval_ms < 60_000 || value.interval_ms > 86_400_000
      || Object.keys(value).some(key => !['capability_id', 'arguments', 'interval_ms', 'state_paths'].includes(key))) {
      throw new Error('rolling_poll needs capability_id, arguments, and interval_ms from 60000 to 86400000')
    }
    if (value.state_paths !== undefined && (!Array.isArray(value.state_paths) || value.state_paths.length < 1 || value.state_paths.length > 32
      || value.state_paths.some(path => typeof path !== 'string' || path.length > 300 || !path.startsWith('/')))) {
      throw new Error('rolling_poll.state_paths must be 1–32 JSON pointers into the public result data')
    }
    return value as unknown as RollingPollSpec
  }

  attach(sessionId: string, monitorId: string, taskIds: string[], registration: JsonObject, spec: RollingPollSpec, data: JsonObject): JsonObject {
    const key = digest({ session_id: sessionId, task_ids: [...taskIds].sort(), spec })
    const baseline = stateDigest(data, spec.state_paths)
    const epoch = this.state.epochs[sessionId] ?? 0
    const previous = this.state.groups[key]
    this.state.groups[key] = previous && previous.baseline === baseline && previous.epoch === epoch
      ? previous : { session_id: sessionId, task_ids: taskIds, spec, baseline, warmups: 0, epoch }
    this.state.monitors[monitorId] = { group: key, registration: JSON.parse(JSON.stringify(registration)) }
    this.persist()
    return { poll_group: key, baseline_sha256: baseline, public_observation: data,
      monitor_id: monitorId, task_ids: taskIds, rolling_poll: spec as unknown as JsonObject }
  }

  /** A new user instruction invalidates old polling assumptions, even before task notes are rewritten. */
  invalidate(sessionId: string): void {
    if (this.mode !== 'rolling') return
    // Tasks can be delegated/cancelled from a different Session. Human input
    // conservatively invalidates every plan rather than assuming its scope.
    for (const id of new Set([sessionId, ...Object.values(this.state.groups).map(group => group.session_id)])) {
      this.state.epochs[id] = (this.state.epochs[id] ?? 0) + 1
    }
    this.persist()
  }

  hasPoll(body: JsonObject): boolean {
    return this.mode === 'rolling' && body.source === 'time' && this.state.monitors[String(body.monitor_id)] !== undefined
  }

  plan(monitorId: string): RollingPollSpec | undefined {
    const binding = this.mode === 'rolling' ? this.state.monitors[monitorId] : undefined
    return binding ? structuredClone(this.state.groups[binding.group]!.spec) : undefined
  }

  async decide(body: JsonObject, taskIds: readonly string[], read: (spec: RollingPollSpec) => Promise<JsonObject>,
    rearm: (registration: JsonObject, interval: number) => Promise<JsonObject>): Promise<RollingPollDecision | undefined> {
    if (this.mode !== 'rolling' || body.source !== 'time') return
    const binding = this.state.monitors[String(body.monitor_id)]
    if (!binding) return // Normal reminders/deadlines remain model-defined checkpoints.
    const key = String(body.event_id)
    const cached = this.state.outcomes[key]
    if (cached) return { suppress: cached.suppress === true, reason: String(cached.reason), details: cached }
    const group = this.state.groups[binding.group]!
    const generation = this.generation
    const ensureCurrent = () => {
      if (generation !== this.generation) throw new Error('Rolling plan cleared or disposed')
    }
    const details: JsonObject = { poll_group: binding.group, monitor_id: body.monitor_id ?? null,
      capability_id: group.spec.capability_id, arguments: group.spec.arguments,
      rolling_poll: group.spec as unknown as JsonObject,
      state_paths: group.spec.state_paths ?? null, baseline_sha256: group.baseline }
    const finish = (suppress: boolean, reason: string, extra: JsonObject = {}): RollingPollDecision => {
      ensureCurrent()
      const outcome = { ...details, ...extra, suppress, reason }
      this.state.outcomes[key] = outcome
      // Full observations belong in append-only trajectory evidence. Keep a
      // bounded recent replay cache here; admission owns durable event ACKs.
      for (const old of Object.keys(this.state.outcomes).slice(0, -64)) delete this.state.outcomes[old]
      this.persist()
      return { suppress, reason, details: outcome }
    }
    if (taskIds.length !== group.task_ids.length || group.task_ids.some(id => !taskIds.includes(id))
      || group.epoch !== (this.state.epochs[group.session_id] ?? 0)) {
      return finish(false, 'poll_context_changed')
    }
    if (group.warmups < 2) {
      group.warmups++
      return finish(false, 'poll_warmup_checkpoint', { checkpoint_number: group.warmups })
    }
    let data: JsonObject
    let current: string
    try { data = await read(group.spec); current = stateDigest(data, group.spec.state_paths) }
    catch (error) { return finish(false, 'poll_observation_unavailable', { error: String(error) }) }
    ensureCurrent()
    if (group.epoch !== (this.state.epochs[group.session_id] ?? 0)) return finish(false, 'poll_context_changed')
    if (current !== group.baseline) {
      group.baseline = current; group.warmups = 0
      return finish(false, 'poll_state_changed', { current_sha256: current, public_observation: data })
    }
    try {
      // A new real Android monitor must exist before the old event is ACKed.
      const scheduled = await rearm(binding.registration, group.spec.interval_ms)
      ensureCurrent()
      if (scheduled.status !== 'success' || !object(scheduled.data) || typeof scheduled.data.monitor_id !== 'string') {
        return finish(false, 'poll_rearm_failed', { public_observation: data, rearm_result: scheduled })
      }
      if (this.state.groups[binding.group]!.baseline !== current) {
        return finish(false, 'poll_state_changed_during_rearm', { public_observation: data, rearm_result: scheduled })
      }
      if (group.epoch !== (this.state.epochs[group.session_id] ?? 0)) return finish(false, 'poll_context_changed', { rearm_result: scheduled })
      return finish(true, 'rolling_unchanged_poll', { current_sha256: current,
        public_observation: data, next_monitor_id: scheduled.data.monitor_id, rearm_result: scheduled })
    } catch (error) { return finish(false, 'poll_rearm_failed', { public_observation: data, error: String(error) }) }
  }

  forget(monitorId: string): void { delete this.state.monitors[monitorId]; this.persist() }
  cancel(): void { this.generation++; this.controller.abort(new Error('Rolling plan cleared or disposed')) }
  clear(): void {
    this.cancel(); this.controller = new AbortController()
    this.state = { schema_version: 1, groups: {}, monitors: {}, outcomes: {}, epochs: {} }
  }
  private persist(): void {
    const temporary = `${this.path}.${randomUUID()}.tmp`
    writeFileSync(temporary, JSON.stringify(this.state), { mode: 0o600 })
    const file = openSync(temporary, 'r')
    try { fsyncSync(file) } finally { closeSync(file) }
    renameSync(temporary, this.path)
    const directory = openSync(dirname(this.path), 'r')
    try { fsyncSync(directory) } finally { closeSync(directory) }
  }
}

export async function rollingRead(ctx: Context, agent: Agent, spec: RollingPollSpec, callId: string, signal: AbortSignal): Promise<JsonObject> {
  const descriptor = ctx.osCapabilities.list().find(item => item.capabilityId === spec.capability_id)
  if (!descriptor || descriptor.sideEffect !== 'none' || descriptor.requiresUserPresence
    || spec.capability_id.startsWith('os.') || descriptor.backend.includes('GUI')) {
    throw new Error('Rolling probes require a discovered read-only non-GUI capability without user-presence requirements')
  }
  const result = await ctx.tools.execute({ name: 'os_call', arguments: { capability_id: spec.capability_id, arguments: spec.arguments },
    agent, signal, callId: callId as never })
  if (result.isError || !object(result.value) || result.value.status !== 'success' || !object(result.value.data)) {
    throw new Error('Rolling public read did not return successful object data')
  }
  return result.value.data
}

function stateDigest(data: JsonObject, paths?: string[]): string {
  if (!paths) return digest(data)
  const values: JsonObject = {}
  for (const path of paths) {
    let value: JsonValue = data
    for (const part of path.slice(1).split('/').map(piece => piece.replace(/~1/g, '/').replace(/~0/g, '~'))) {
      if (value === null || typeof value !== 'object' || !Object.prototype.hasOwnProperty.call(value, part)) {
        throw new Error(`Rolling state path is unavailable: ${path}`)
      }
      value = (value as JsonObject)[part]!
    }
    values[path] = value
  }
  return digest(values)
}
function digest(value: unknown): string { return createHash('sha256').update(canonicalJson(value as JsonValue)).digest('hex') }
function object(value: unknown): value is JsonObject { return value !== null && typeof value === 'object' && !Array.isArray(value) }
