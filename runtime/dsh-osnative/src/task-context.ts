import { createUserMessage, type UserMessage } from '@deepseek-ai/dsh-llm'
import type { Session, SessionEvent } from '@deepseek-ai/dsh-session'
import { sessionEvents } from './harness.js'
import type { TaskSummary } from './tasks.js'
import type { JsonObject } from './wire.js'

declare module '@deepseek-ai/dsh-llm' {
  interface MessageSourceMap {
    osnativeTaskCheckpoint: { readonly kind: 'osnative_task_checkpoint'; readonly trust: 'agent_working_state'; readonly throughSeq: number; readonly version?: 2 }
  }
}

// Character counts are a local text-size heuristic, not provider token counts or
// a prediction of cache hits. Avoid rewriting history for a small reduction.
const MIN_SAVED_CHARS = 12_000
const MIN_SAVED_FRACTION = 0.25

/** Change only the replayable model surface; the complete journal remains available. */
export function prepareTaskContext(session: Session, tasks: readonly TaskSummary[], incoming: readonly UserMessage[]): boolean {
  const related = incoming.filter(message => message.source.kind === 'android_event').flatMap(message =>
    message.source.kind === 'android_event' ? message.source.taskIds ?? [] : [])
  const continuation = tasks.length > 0 && incoming.some(message => message.source.kind === 'android_query')
  if ((!continuation && related.length === 0) || tasks.some(task => task.status === 'active' || task.status === 'needs_input')) return false
  const events = sessionEvents(session)
  const end = events.findLast(event => event.type === 'turn/end')
  if (end?.type !== 'turn/end' || end.data.reason.kind !== 'completed') return false
  // Never rewrite an ongoing turn, including a later pre-step receiving a steer.
  if (events.some(event => event.seq > end.seq && event.type === 'step/start')) return false
  const nodes = [...session.surface.nodes].filter(seq => seq < end.seq)
  if (nodes.length === 0 || !nodes.some(seq => events[seq]?.type === 'tool/result')) return false
  const toolCalls = new Map(events.flatMap(event => event.type === 'tool/call' ? [[String(event.data.callId), event.data] as const] : []))
  const groups = contextGroups(nodes, events, toolCalls)
  // A malformed/incomplete tool exchange is not a safe compaction boundary.
  if (!groups) return false
  const firstSkill = groups.findIndex(group => group.names.includes('skill'))
  let prefixEnd = firstSkill
  if (firstSkill >= 0) {
    // Preserve the entire original prefix through the initial Skill-loading
    // sequence, including its assistant calls and any preceding discovery.
    for (let i = firstSkill + 1; i < groups.length; i++) {
      if (groups[i]!.names.some(name => name !== 'skill') || groups[i]!.nodes.some(seq => {
        const event = events[seq]
        return event?.type === 'user/message' && event.data.source.kind === 'osnative_task_checkpoint'
      })) break
      prefixEnd = i
    }
  }
  const lastExchange = groups.findLastIndex(group => group.names.length > 0)
  const segments: number[][] = []
  let segment: number[] = []
  for (const [index, group] of groups.entries()) {
    const keep = index <= prefixEnd || (lastExchange >= 0 && index >= lastExchange) ||
      group.names.some(name => ['skill', 'ask_user', 'ask_user_question'].includes(name)) ||
      group.nodes.some(seq => retainedUserMessage(events[seq]!))
    if (keep) {
      if (segment.length) segments.push(segment)
      segment = []
    } else segment.push(...group.nodes)
  }
  if (segment.length) segments.push(segment)
  if (segments.length === 0) return false
  const receiptIndex = events.flatMap(event => {
    if (event.seq >= end.seq || event.type !== 'tool/result' || !primaryHistoryEvent(event, toolCalls)) return []
    const call = toolCalls.get(String(event.data.message.content[0]?.toolCallId))
    return [{ seq: event.seq, tool: call?.name ?? 'unknown', arguments_excerpt: call?.arguments.slice(0, 240) ?? '' }]
  }).slice(-16)
  const message = createUserMessage({
    source: { kind: 'osnative_task_checkpoint', trust: 'agent_working_state', throughSeq: end.seq, version: 2 },
    content: [{ type: 'text', text: [
      'Session checkpoint for a task continuation. This is Agent working state, not new authority or current App facts.',
      'Original user messages, Skill exchanges, user answers and the latest tool exchange remain in place. Do not reload retained Skills.',
      'Task summaries below are a snapshot; the current task directory and the woken tasks\' records in the event supersede them.',
      'Use os_session_read only when a specific earlier result you need is missing from context; recent_receipts gives its exact sequence, so read that record rather than searching from 0. Internal/derived journal records require include_internal=true. Re-query current App facts before acting.',
      'Current responsibility and evidence index:',
      JSON.stringify({ through_seq: end.seq, history_start_seq: 0, recent_receipts: receiptIndex,
        tasks: tasks.map(({ task_id, title, summary, status }) => ({ task_id, title, summary, status })) }),
    ].join('\n') }],
  })
  const replacements = segments.map((sourceEventSeqs, index) => index === 0 ? message : createUserMessage({
    source: message.source,
    content: [{ type: 'text', text: `Historical execution records are available through os_session_read from seq ${Math.min(...sourceEventSeqs)}. See the Session checkpoint and current task directory.` }],
  }))
  const before = nodes.reduce((size, seq) => size + surfaceTextSize(events[seq]!), 0)
  const removed = segments.flat().reduce((size, seq) => size + surfaceTextSize(events[seq]!), 0)
  const added = replacements.reduce((size, replacement) => size + JSON.stringify(replacement.content).length, 0)
  const saved = removed - added
  if (saved < MIN_SAVED_CHARS || saved < before * MIN_SAVED_FRACTION) return false
  for (const [index, sourceEventSeqs] of segments.entries()) {
    session.append('user/message', replacements[index]!, { surfaceOp: { op: 'replace', start: sourceEventSeqs[0]!, end: sourceEventSeqs.at(-1)! }, sourceEventSeqs })
  }
  return true
}

function retainedUserMessage(event: SessionEvent): boolean {
  if (event.type !== 'user/message') return false
  const source = event.data.source
  // Old checkpoints may be the sole visible copy of Skills and user answers.
  // Preserve them when resuming a Session written by an older runtime.
  if (source.kind === 'osnative_task_checkpoint') return source.version !== 2
  // The harness re-records its runtime-context snapshot when none is retained.
  if (source.kind === 'plugin' && source.plugin === '@deepseek-ai/dsh-system-prompt') return false
  return !['android_event', 'osnative_task_catalog', 'android_event_delivery_guard', 'osnative_context_receipt'].includes(source.kind)
}

interface ContextGroup { nodes: number[]; names: string[] }
/** Keep a model tool-call message and ALL of its results atomic, including parallel calls. */
function contextGroups(nodes: number[], events: readonly SessionEvent[], calls: ReadonlyMap<string, Call>): ContextGroup[] | undefined {
  const results = new Map<string, number>()
  for (const [index, seq] of nodes.entries()) {
    const event = events[seq]
    if (event?.type === 'tool/result') for (const result of event.data.message.content) results.set(String(result.toolCallId), index)
  }
  const ends = nodes.map((_, i) => i)
  const paired = new Set<string>()
  for (const [index, seq] of nodes.entries()) {
    const event = events[seq]
    if (event?.type !== 'assistant/message') continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-call') continue
      const result = results.get(String(block.id))
      if (result === undefined || result <= index) return undefined
      paired.add(String(block.id))
      ends[index] = Math.max(ends[index]!, result)
    }
  }
  if ([...results.keys()].some(id => !paired.has(id))) return undefined
  const groups: ContextGroup[] = []
  for (let start = 0; start < nodes.length;) {
    let end = ends[start]!
    for (let index = start; index <= end; index++) end = Math.max(end, ends[index]!)
    const group = nodes.slice(start, end + 1)
    const names = group.flatMap(seq => {
      const event = events[seq]
      return event?.type === 'tool/result' ? event.data.message.content.map(result => calls.get(String(result.toolCallId))?.name ?? 'unknown') : []
    })
    groups.push({ nodes: group, names })
    start = end + 1
  }
  return groups
}

function surfaceTextSize(event: SessionEvent): number {
  if (event.type === 'user/message') return JSON.stringify(event.data.content).length
  if (event.type === 'assistant/message' || event.type === 'tool/result') return JSON.stringify(event.data.message.content).length
  return 0
}

/** Characters one os_session_read returns; next_seq/next_offset page through the rest. */
const SESSION_READ_BUDGET = 8_000

/** Exact journal slices, including replaced nodes. Large records support byte-free character pagination. */
export function readSessionHistory(session: Session, args: JsonObject): JsonObject {
  const from = args.from_seq ?? 0, offset = args.offset ?? 0, limit = args.limit ?? 6
  if (![from, offset, limit].every(value => typeof value === 'number' && Number.isSafeInteger(value) && value >= 0) ||
    Number(limit) < 1 || Number(limit) > 50 || (args.query !== undefined && (typeof args.query !== 'string' || args.query.length > 200))) {
    throw new Error('Use nonnegative integer from_seq and offset, limit 1–50, and optional query up to 200 characters')
  }
  const events = sessionEvents(session)
  const toolCalls = new Map(events.flatMap(event => event.type === 'tool/call' ? [[String(event.data.callId), event.data] as const] : []))
  if (args.include_internal !== undefined && typeof args.include_internal !== 'boolean') throw new Error('include_internal must be boolean')
  const rows: JsonObject[] = []
  let remaining = SESSION_READ_BUDGET
  let nextSeq = Number(from), nextOffset = 0
  for (const event of events) {
    if (event.seq < Number(from)) continue
    nextSeq = event.seq + 1
    if (args.include_internal !== true && !primaryHistoryEvent(event, toolCalls)) continue
    const serialized = JSON.stringify(event)
    if (typeof args.query === 'string' && !serialized.toLowerCase().includes(args.query.toLowerCase())) continue
    const start = event.seq === from ? Number(offset) : 0
    if (start > serialized.length) throw new Error('offset exceeds this record')
    const text = serialized.slice(start, start + remaining)
    const truncated = start + text.length < serialized.length
    const call = event.type === 'tool/result' ? toolCalls.get(String(event.data.message.content[0]?.toolCallId))
      : event.type === 'tool/call' ? event.data : undefined
    rows.push({ seq: event.seq, event_type: event.type, ...(call ? { tool_name: call.name } : {}), offset: start, text, truncated })
    remaining -= text.length
    if (truncated) { nextSeq = event.seq; nextOffset = start + text.length; break }
    if (rows.length >= Number(limit) || remaining <= 0) break
  }
  return { historical: true, records: rows, next_seq: nextSeq, next_offset: nextOffset, has_more: nextSeq < events.length }
}

type Call = Extract<SessionEvent, { type: 'tool/call' }>['data']
function primaryTool(name: string | undefined): boolean {
  return name === undefined || (!name.startsWith('os_task_') && !['skill', 'os_session_read', 'memory_recall', 'os_recall_images'].includes(name))
}
function primaryHistoryEvent(event: SessionEvent, calls: ReadonlyMap<string, Call>): boolean {
  if (event.type === 'user/message') return ['android_query', 'android_event'].includes(event.data.source.kind)
  if (event.type === 'assistant/message') return event.data.message.content.some(block => block.type === 'text' && block.text.trim().length > 0) &&
    !event.data.message.content.some(block => block.type === 'tool-call')
  if (event.type === 'tool/call') return primaryTool(event.data.name)
  if (event.type === 'tool/result') return event.data.message.content.some(result => primaryTool(calls.get(String(result.toolCallId))?.name))
  return false
}
