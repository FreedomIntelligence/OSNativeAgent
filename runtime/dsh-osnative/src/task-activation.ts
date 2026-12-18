import { createHash, randomUUID } from 'node:crypto'
import { existsSync, readFileSync, writeFileSync, renameSync, openSync, fsyncSync, closeSync } from 'node:fs'
import { dirname } from 'node:path'
import type { TaskSummary } from './tasks.js'
import type { JsonObject } from './wire.js'

interface MonitorBinding { session_id: string; task_ids: string[]; removed?: boolean }
interface Receipt { session_id: string; key: string; fingerprint: string; task_ids: string[]; processed: boolean; delivered: boolean }
interface ProcessedObservation { fingerprint: string; revisions: string }
interface ActivationState {
  schema_version: 1
  monitors: Record<string, MonitorBinding>
  receipts: Record<string, Receipt>
  processed: Record<string, ProcessedObservation>
  skipped: Record<string, { reason: string; task_ids: string[] }>
}
export interface ActivationDecision {
  readonly taskIds: string[]
  readonly skip?: 'duplicate_delivery' | 'closed_tasks' | 'removed_monitors' | 'unchanged_observation'
}
const emptyState = (): ActivationState => ({ schema_version: 1, monitors: {}, receipts: {}, processed: {}, skipped: {} })

/** Durable admission state is separate from the large Session transcript. */
export class TaskActivationStore {
  private state: ActivationState
  constructor(private readonly path: string, private readonly tasks: () => readonly TaskSummary[]) {
    this.state = existsSync(path) ? JSON.parse(readFileSync(path, 'utf8')) as ActivationState : emptyState()
    if (this.state.schema_version !== 1 || !this.state.monitors || !this.state.receipts || !this.state.processed || !this.state.skipped) {
      throw new Error('Invalid task activation state')
    }
  }

  registrationTasks(sessionId: string, requested: unknown): string[] {
    const available = this.tasks().filter(open)
    if (requested === undefined) {
      const local = available.filter(task => task.session_id === sessionId)
      const candidates = local.length ? local : available
      if (candidates.length > 1) throw new Error('Supply task_ids when several open tasks could apply')
      return candidates.map(task => task.task_id)
    }
    if (!Array.isArray(requested) || requested.length < 1 || requested.length > 32 ||
      requested.some(id => typeof id !== 'string' || !available.some(task => task.task_id === id))) {
      throw new Error('task_ids must name open tasks in this Agent workspace')
    }
    return [...new Set(requested as string[])]
  }

  bind(sessionId: string, monitorId: string, taskIds: readonly string[]): void {
    if (taskIds.length === 0) return // Legacy / immediate watches remain supported.
    const previous = this.state.monitors[monitorId]
    if (previous && previous.session_id !== sessionId) throw new Error('Monitor owner mismatch')
    this.state.monitors[monitorId] = { session_id: sessionId, task_ids: [...taskIds] }
    this.persist()
  }

  forget(sessionId: string, monitorId: string): void {
    if (this.state.monitors[monitorId]?.session_id !== sessionId) return
    // Keep the binding as a tombstone so a late queued event is still scoped.
    // Task closure is checked independently; removing a monitor cannot cancel
    // a still-active task or erase an already accepted operation.
    this.state.monitors[monitorId]!.removed = true
    this.persist()
  }

  monitorTasks(sessionId: string, monitorId: string): string[] {
    const binding = this.state.monitors[monitorId]
    return binding?.session_id === sessionId ? [...binding.task_ids] : []
  }

  orphanedMonitors(sessionId: string): string[] {
    const active = new Set(this.tasks().filter(open).map(task => task.task_id))
    return Object.entries(this.state.monitors).filter(([, binding]) =>
      binding.session_id === sessionId && !binding.removed && binding.task_ids.every(id => !active.has(id))).map(([id]) => id)
  }

  closedTaskMonitors(taskId: string): { monitor_id: string; session_id: string }[] {
    const active = new Set(this.tasks().filter(open).map(task => task.task_id))
    return Object.entries(this.state.monitors).filter(([, binding]) =>
      !binding.removed && binding.task_ids.includes(taskId) && binding.task_ids.every(id => !active.has(id)))
      .map(([monitor_id, binding]) => ({ monitor_id, session_id: binding.session_id }))
  }

  inspect(body: JsonObject): ActivationDecision {
    const sessionId = String(body.session_id)
    const bindings = monitorIds(body).map(id => this.state.monitors[id])
    const known = bindings.filter((binding): binding is MonitorBinding => binding?.session_id === sessionId)
    const associated = new Set(known.flatMap(binding => binding.task_ids))
    const taskIds = this.tasks().filter(task => associated.has(task.task_id) && open(task))
      .map(task => task.task_id).sort()
    const receipt = this.state.receipts[String(body.event_id)]
    if (receipt?.session_id === sessionId && receipt.delivered) return { taskIds, skip: 'duplicate_delivery' }
    if (bindings.length > 0 && known.length === bindings.length && taskIds.length === 0) return { taskIds, skip: 'closed_tasks' }
    if (known.length > 0 && known.length === bindings.length && known.every(binding => binding.removed)) return { taskIds, skip: 'removed_monitors' }
    const processed = this.state.processed[observationKey(body)]
    // Do not infer completion of legacy/unbound watches. Active/needs_input
    // tasks may still have unfinished work even when the last value repeats.
    const tasks = this.tasks().filter(task => taskIds.includes(task.task_id))
    if (body.source === 'notification' && known.length === bindings.length && tasks.length > 0 &&
        tasks.every(task => task.status === 'waiting') && processed?.fingerprint === fingerprint(body) &&
        processed.revisions === revisions(tasks)) return { taskIds, skip: 'unchanged_observation' }
    return { taskIds }
  }

  stage(body: JsonObject, taskIds: readonly string[]): void {
    if (this.state.receipts[String(body.event_id)]) return
    this.state.receipts[String(body.event_id)] = { session_id: String(body.session_id),
      key: observationKey(body), fingerprint: fingerprint(body), task_ids: [...taskIds], processed: false, delivered: false }
    this.persist()
  }

  accepted(body: JsonObject): void {
    const receipt = this.state.receipts[String(body.event_id)]
    if (!receipt) throw new Error('Activation was not staged')
    receipt.delivered = true
    this.persist()
  }

  discard(body: JsonObject, decision: ActivationDecision): void {
    this.state.skipped[String(body.event_id)] = { reason: decision.skip!, task_ids: decision.taskIds }
    this.persist()
  }

  finished(sessionId: string, eventIds: readonly string[], success: boolean): void {
    for (const id of eventIds) {
      const receipt = this.state.receipts[id]
      if (!receipt || receipt.session_id !== sessionId) continue
      receipt.processed = success
      if (success) this.state.processed[receipt.key] = { fingerprint: receipt.fingerprint,
        revisions: revisions(this.tasks().filter(task => receipt.task_ids.includes(task.task_id))) }
      else delete this.state.processed[receipt.key]
    }
    if (eventIds.length > 0) this.persist()
  }

  clear(): void { this.state = emptyState() }

  private persist(): void {
    const temp = this.path + '.' + randomUUID() + '.tmp'
    const fd = openSync(temp, 'wx', 0o600)
    try { writeFileSync(fd, JSON.stringify(this.state) + '\n'); fsyncSync(fd) } finally { closeSync(fd) }
    renameSync(temp, this.path)
    const dir = openSync(dirname(this.path), 'r')
    try { fsyncSync(dir) } finally { closeSync(dir) }
  }
}

function open(task: TaskSummary): boolean { return task.status !== 'completed' && task.status !== 'cancelled' }
function revisions(tasks: readonly TaskSummary[]): string {
  return tasks.map(task => `${task.task_id}:${task.revision}`).sort().join(',')
}
function monitorIds(body: JsonObject): string[] {
  const ids = Array.isArray(body.matched_monitor_ids) ? body.matched_monitor_ids : [body.monitor_id]
  return [...new Set(ids.filter((id): id is string => typeof id === 'string'))].sort()
}
function observationKey(body: JsonObject): string {
  const observation = object(body.observation)
  return JSON.stringify([body.session_id, monitorIds(body), body.source, body.package,
    observation.entity_id ?? observation.notification_handle ?? null, observation.change_type ?? null])
}
function fingerprint(body: JsonObject): string {
  const observation = { ...object(body.observation) }
  // A documented object revision is stable across reposting. Otherwise retain
  // notification post_time so two new identical messages are not conflated.
  if (observation.resource_version !== undefined && observation.entity_id !== undefined) delete observation.post_time
  return createHash('sha256').update(JSON.stringify(Object.entries(observation).sort(([a], [b]) => a.localeCompare(b)))).digest('hex')
}
function object(value: unknown): JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value) ? value as JsonObject : {}
}
