import { randomUUID } from 'node:crypto'
import { appendFileSync, closeSync, existsSync, fsyncSync, mkdirSync, openSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'
import type { TaskSummary } from './tasks.js'
import type { JsonObject } from './wire.js'

/**
 * Public phone observations retained independently of monitor matches.
 * An entry never activates a task by itself: it is review context that
 * a later wake-up of a task (or a cross-task classification) can consult.
 */
export interface JournalEntry {
  readonly seq: number
  readonly observation_id: string
  /** Host clock; used only to order arrivals and to scope a new task. */
  readonly received_at: string
  /** Android clock, when the source supplied it. */
  readonly occurred_at: string | null
  readonly source: 'notification' | 'app_event' | 'device_state'
  readonly event_type: string
  readonly package: string | null
  /** Whether any Session subscription matched it when it arrived. */
  readonly monitored: boolean
  readonly observation?: JsonObject
  readonly reason?: string
  readonly changed?: JsonObject
}

/** Model-facing form: compact, without runtime bookkeeping. */
export interface BackgroundObservation {
  readonly observation_id: string
  readonly source: JournalEntry['source']
  readonly event_type: string
  readonly package: string | null
  readonly occurred_at: string | null
  readonly monitored: boolean
  readonly text?: string
  readonly changed?: JsonObject
  readonly reason?: string
}

export interface PendingOptions {
  readonly exclude?: ReadonlySet<string>
  readonly limit?: number
  readonly maxChars?: number
  /** Add one merged device-state entry; Session executors already receive OS state deltas. */
  readonly state?: boolean
}

const MAX_ENTRIES = 1000
const COMPACT_LINES = 4 * MAX_ENTRIES
const CONTENT_SOURCES = new Set(['notification', 'app_event'])
// Sample timestamps change on every read and would turn each delta into noise.
const VOLATILE_STATE_KEYS = new Set(['observed_at', 'sampled_at', 'time', 'utc_time'])

export class WorldJournal {
  private retained: JournalEntry[] = []
  private readonly ids = new Set<string>()
  private cursors: Record<string, number> = {}
  private lines = 0
  private nextSeq = 1

  constructor(private readonly path: string, private readonly cursorPath: string) {
    mkdirSync(dirname(path), { recursive: true, mode: 0o700 })
    if (existsSync(path)) {
      for (const line of readFileSync(path, 'utf8').split('\n')) {
        if (!line.trim()) continue
        this.lines += 1
        try { this.retain(JSON.parse(line) as JournalEntry) } catch { /* A torn final line is not evidence. */ }
      }
    }
    if (existsSync(cursorPath)) this.cursors = JSON.parse(readFileSync(cursorPath, 'utf8')) as Record<string, number>
  }

  head(): number { return this.nextSeq - 1 }

  /** Notification/App-event frames from Android, live, replayed or via a monitor delivery. */
  observe(body: JsonObject): JournalEntry | undefined {
    if (typeof body.observation_id !== 'string' || typeof body.source !== 'string' || !CONTENT_SOURCES.has(body.source)) return undefined
    if (body.source === 'notification' && body.event_type !== 'posted' && body.event_type !== 'updated') return undefined
    return this.append({
      observation_id: body.observation_id, occurred_at: typeof body.occurred_at === 'string' ? body.occurred_at : null,
      source: body.source as JournalEntry['source'], event_type: String(body.event_type ?? 'unknown'),
      package: typeof body.package === 'string' ? body.package : null,
      // A session.event delivery is itself a match; a world.observation says so explicitly.
      monitored: body.monitored === true || typeof body.monitor_id === 'string',
      observation: isObject(body.observation) ? body.observation : {},
    })
  }

  /** One accepted Android state delta, minus fields that only changed their sample time. */
  observeState(id: string, occurredAt: string, reason: string, changed: JsonObject): JournalEntry | undefined {
    const stable = Object.fromEntries(Object.entries(changed).map(([key, value]) => [key, withoutVolatile(value)]))
    if (Object.keys(stable).length === 0) return undefined
    return this.append({ observation_id: id, occurred_at: occurredAt, source: 'device_state', event_type: 'changed',
      package: null, monitored: false, reason, changed: stable as JsonObject })
  }

  /**
   * Entries this task has not yet reviewed, newest kept when bounded. A task
   * without a cursor reviews only what arrived after it was created.
   */
  pendingFor(task: Pick<TaskSummary, 'task_id' | 'created_at'>, options: PendingOptions = {}): JournalEntry[] {
    const cursor = this.cursors[task.task_id]
    const unseen = this.retained.filter(entry => (cursor === undefined ? entry.received_at >= task.created_at : entry.seq > cursor)
      && !options.exclude?.has(entry.observation_id))
    const limit = options.limit ?? 20, maxChars = options.maxChars ?? 8_000
    const selected: JournalEntry[] = []
    let chars = 0
    // Frequent state deltas (battery percent, network) must not crowd out messages.
    for (const entry of unseen.filter(item => item.source !== 'device_state').reverse()) {
      const size = JSON.stringify(background(entry)).length
      if (selected.length >= limit || (selected.length > 0 && chars + size > maxChars)) break
      selected.push(entry)
      chars += size
    }
    const states = options.state ? unseen.filter(item => item.source === 'device_state') : []
    if (states.length > 0) selected.push(mergeStates(states))
    return selected.sort((a, b) => a.seq - b.seq)
  }

  /** Retained entries by observation id, in arrival order; evicted ids are omitted. */
  entries(ids: ReadonlySet<string>): JournalEntry[] {
    return this.retained.filter(entry => ids.has(entry.observation_id))
  }

  /** Mark everything up to seq as reviewed for these tasks. Monotonic and durable. */
  advance(taskIds: readonly string[], seq: number): void {
    let changed = false
    for (const id of taskIds) {
      if ((this.cursors[id] ?? -1) >= seq) continue
      this.cursors[id] = seq
      changed = true
    }
    if (changed) atomicWrite(this.cursorPath, JSON.stringify(this.cursors))
  }

  /** The task service archives the directory; only in-memory state is reset here. */
  clear(): void {
    this.retained = []
    this.ids.clear()
    this.cursors = {}
    this.lines = 0
    this.nextSeq = 1
  }

  private append(fields: Omit<JournalEntry, 'seq' | 'received_at'>): JournalEntry | undefined {
    if (this.ids.has(fields.observation_id)) return undefined
    const entry: JournalEntry = { seq: this.nextSeq, received_at: new Date().toISOString(), ...fields }
    appendFileSync(this.path, JSON.stringify(entry) + '\n', { mode: 0o600 })
    this.lines += 1
    this.retain(entry)
    if (this.lines > COMPACT_LINES) {
      atomicWrite(this.path, this.retained.map(item => JSON.stringify(item) + '\n').join(''))
      this.lines = this.retained.length
    }
    return entry
  }

  private retain(entry: JournalEntry): void {
    if (this.ids.has(entry.observation_id)) return
    this.retained.push(entry)
    this.ids.add(entry.observation_id)
    this.nextSeq = Math.max(this.nextSeq, entry.seq + 1)
    while (this.retained.length > MAX_ENTRIES) this.ids.delete(this.retained.shift()!.observation_id)
  }
}

export function background(entry: JournalEntry): BackgroundObservation {
  const text = typeof entry.observation?.text === 'string' ? entry.observation.text : undefined
  return {
    observation_id: entry.observation_id, source: entry.source, event_type: entry.event_type, package: entry.package,
    occurred_at: entry.occurred_at, monitored: entry.monitored,
    ...(text === undefined ? {} : { text }),
    ...(entry.source === 'app_event' && text === undefined && entry.observation ? { changed: entry.observation } : {}),
    ...(entry.changed === undefined ? {} : { changed: entry.changed }),
    ...(entry.reason === undefined ? {} : { reason: entry.reason }),
  }
}

/** Later fields supersede earlier ones; the reasons keep what happened in between. */
function mergeStates(states: readonly JournalEntry[]): JournalEntry {
  const last = states.at(-1)!
  const reasons = [...new Set(states.map(state => state.reason ?? 'changed'))].join(', ').slice(0, 300)
  return { ...last, reason: reasons, changed: Object.assign({}, ...states.map(state => state.changed ?? {})) as JsonObject }
}

function withoutVolatile(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(withoutVolatile)
  if (!isObject(value)) return value
  return Object.fromEntries(Object.entries(value).filter(([key]) => !VOLATILE_STATE_KEYS.has(key))
    .map(([key, item]) => [key, withoutVolatile(item)]))
}

function isObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function atomicWrite(path: string, value: string): void {
  const temp = path + '.' + randomUUID() + '.tmp'
  const fd = openSync(temp, 'wx', 0o600)
  try { writeFileSync(fd, value); fsyncSync(fd) } finally { closeSync(fd) }
  renameSync(temp, path)
  const dir = openSync(dirname(path), 'r')
  try { fsyncSync(dir) } finally { closeSync(dir) }
}
