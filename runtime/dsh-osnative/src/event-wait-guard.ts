import type { Context } from '@deepseek-ai/cordis'
import { createUserMessage } from '@deepseek-ai/dsh-llm'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import { canonicalJson, type JsonValue } from './wire.js'
import { sessionEvents } from './harness.js'
import { receiptHasFailure } from './task-result-state.js'
import './tasks.js'
import './sessions.js'

declare module '@deepseek-ai/dsh-llm' {
  interface MessageSourceMap {
    androidEventWaitGuard: { readonly kind: 'android_event_wait_guard'; readonly trust: 'runtime_policy' }
  }
}

const BOOKKEEPING = new Set(['os_task_list', 'os_task_read', 'os_task_create', 'os_task_update',
  'os_session_read', 'os_monitor_list', 'os_monitor_register', 'os_monitor_remove', 'os_search_tools',
  'system_context_get', 'system_time_locale_get', 'skill', 'os_wait_for_event',
  'system.context.get', 'system.time.locale.get', 'os.monitor.list', 'os.monitor.register', 'os.monitor.remove'])
const EXTERNAL_INPUT = new Set(['user', 'android_query', 'android_user_reply', 'android_event'])
const WARNING_READS = 4

/** Detect interleaved read/register/note cycles, independent of App or task content. */
export function eventWaitLoop(events: readonly SessionEvent[], turn: number,
  isRead: (name: string, args: JsonValue) => boolean): { kind: 'warn'; tool: string; reads: number } | undefined {
  const start = events.findLastIndex(event => event.type === 'turn/start' && event.data.turn === turn)
  if (start < 0) return
  const calls = new Map<string, { name: string; args: JsonValue }>()
  const reads = new Map<string, { value: string; count: number; registrations: number; name: string }>()
  let registrations = 0, reminded = false
  for (const event of events.slice(start + 1)) {
    if (event.type === 'user/message') {
      if (EXTERNAL_INPUT.has(event.data.source.kind)) { reads.clear(); registrations = 0; reminded = false }
      if (event.data.source.kind === 'android_event_wait_guard') reminded = true
    }
    if (event.type === 'agent/inbox/spliced' && event.data.inserted.some(message => message.source.kind === 'android_event_wait_guard')) reminded = true
    if (event.type === 'tool/call') {
      let args: JsonValue
      try { args = typeof event.data.arguments === 'string' ? JSON.parse(event.data.arguments) as JsonValue : event.data.arguments as JsonValue }
      catch { continue }
      let name = event.data.name
      if (name === 'os_call' && args && typeof args === 'object' && !Array.isArray(args)
        && typeof args.capability_id === 'string') { name = args.capability_id; args = args.arguments ?? null }
      calls.set(event.data.callId, { name, args })
    }
    if (event.type !== 'tool/result' || event.data.error !== undefined) continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-result' || block.isError) continue
      const call = calls.get(block.toolCallId)
      if (!call) continue
      const content = block.content.filter(item => item.type === 'text').map(item => item.type === 'text' ? item.text : '').join('')
      let result: Record<string, JsonValue>
      try { result = JSON.parse(content) as Record<string, JsonValue> } catch { continue }
      if (!result || result.status !== 'success' || receiptHasFailure(result)) continue
      if (call.name === 'os_monitor_register' || call.name === 'os.monitor.register') { registrations++; continue }
      if (BOOKKEEPING.has(call.name)) continue
      if (!isRead(call.name, call.args)) { reads.clear(); registrations = 0; continue }
      const key = canonicalJson([call.name, call.args])
      // Broker audit ids and durations are outside data. Retain the actual
      // business payload, including object revisions and changed values.
      const value = canonicalJson(result.data ?? null)
      const previous = reads.get(key)
      reads.set(key, { value, count: previous?.value === value ? previous.count + 1 : 1,
        registrations: previous?.value === value ? previous.registrations : registrations, name: call.name })
    }
  }
  for (const read of reads.values()) {
    // A reminder needs a continuing read/register cycle, not many reads
    // after a few legitimate independent subscriptions were set up once.
    if (registrations - read.registrations < Math.max(2, read.count - 1)) continue
    if (!reminded && read.count >= WARNING_READS) return { kind: 'warn', tool: read.name, reads: read.count }
  }
}

export function installEventWaitGuard(ctx: Context): void {
  ctx.on('agent/pre-step', async ({ agent, turn }, next) => {
    const decision = await next()
    if (decision.kind === 'reject' || !ctx.osSessions?.owns(agent)
      || decision.messages.some(message => EXTERNAL_INPUT.has(message.source.kind))
      || !ctx.osTasks?.store.list().some(task => task.session_id === String(agent.id) && task.status === 'waiting')) return decision
    const loop = eventWaitLoop(sessionEvents(agent.session), turn, name =>
      ctx.osCapabilities?.list().some(capability => (capability.capabilityId === name || capability.toolName === name)
        && capability.sideEffect === 'none') === true)
    if (loop?.kind !== 'warn') return decision
    return { ...decision, messages: [...decision.messages, createUserMessage({
      content: [{ type: 'text', text: [
        `Runtime wait check: ${loop.tool} has returned the same data ${loop.reads} times in this turn while future monitors were repeatedly registered.`,
        'Registration means scheduled, not triggered. No new external event has been consumed between these reads. The device clock and actual Android event provenance determine whether an action is due.',
        'Complete any genuinely available work and required delivery. If only future work remains, reuse verified pending coverage, update the task only if its progress or pending condition changed, and call os_wait_for_event as the last tool call of the response. If the task is already waiting with current notes, no task update is needed.',
        'Do not read unchanged state again, invent a wake-up, or move a pending deadline forward merely to keep executing. This is a one-time diagnostic reminder, not a task failure or permission to skip available work.',
      ].join('\n') }], source: { kind: 'android_event_wait_guard', trust: 'runtime_policy' },
    })] }
  })
}
