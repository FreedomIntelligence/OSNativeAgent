import type { Context } from '@deepseek-ai/cordis'
import type { SessionEvent } from '@deepseek-ai/dsh-session'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { brokerFailure } from './invoker.js'
import { sessionEvents } from './harness.js'
import { needsMonitorRecovery, monitorRecoveryMessage } from './monitor-recovery.js'
import type { JsonObject } from './wire.js'
import './tasks.js'
import { sessionTaskInputs } from './task-inputs.js'
import './sessions.js'

/** End an execution turn, retaining the responsibility and its real OS wake-ups. */
export async function waitForEvent(ctx: Context, args: JsonObject, exec: ToolRunContext): Promise<JsonObject> {
  const agent = exec.agent
  if (!agent || !ctx.osSessions.owns(agent)) return brokerFailure('NO_ANDROID_SESSION', 'Waiting requires an Android-owned Session', false)
  const taskIds = ids(args.task_ids), monitorIds = ids(args.monitor_ids)
  if (!taskIds || !monitorIds) return brokerFailure('INVALID_ARGUMENTS', 'Supply 1–32 distinct task_ids and monitor_ids', false)
  const journal = sessionEvents(agent.session)
  const assistant = journal.findLast(event => event.type === 'assistant/message')
  const calls = assistant?.type === 'assistant/message' ? assistant.data.message.content.filter(block => block.type === 'tool-call') : []
  // The wait may close a response that also records the task and its monitors,
  // but only as the last call, after every earlier call there has returned.
  const finished = new Set(journal.flatMap(event => event.type === 'tool/result'
    ? event.data.message.content.map(block => String(block.toolCallId)) : []))
  const earlier = calls.slice(0, -1)
  if (calls.at(-1)?.name !== 'os_wait_for_event' || earlier.some(call => call.name === 'os_wait_for_event' || !finished.has(String(call.id)))) {
    return brokerFailure('WAIT_MUST_BE_LAST_CALL', 'os_wait_for_event must be the last tool call in its response, after the other calls there have returned', false)
  }
  const sessionId = String(agent.id)
  const open = ctx.osTasks.store.list()
  const updates = args.updates === undefined ? [] : args.updates
  if (!Array.isArray(updates) || updates.length > 32 || updates.some(update => !object(update)
    || !taskIds.includes(String(update.task_id))) || new Set(updates.map(update => object(update) && update.task_id)).size !== updates.length) {
    return brokerFailure('INVALID_ARGUMENTS', 'updates must contain distinct supplied task IDs', false)
  }
  const patches: JsonObject[] = (updates as JsonObject[]).map(update => ({ ...update, status: 'waiting' }))
  // Only an explicit patch may move active work to waiting. User questions and
  // closed responsibilities cannot be silently resolved or reopened by a wait.
  if (patches.some(patch => !open.some(task => task.task_id === patch.task_id && ['active', 'waiting'].includes(task.status)))) {
    return brokerFailure('WAIT_TASK_NOT_READY', 'Only active or waiting tasks can be suspended; resolve pending user questions first', false)
  }
  for (const patch of patches) ctx.osTasks.store.prepareUpdate(patch, sessionTaskInputs(agent.session))
  if (taskIds.some(id => !patches.some(patch => patch.task_id === id) && !open.some(task => task.task_id === id && task.status === 'waiting'))) {
    return brokerFailure('WAIT_TASK_NOT_READY', 'Complete available work and resolve user questions before waiting; each deferred task must have status waiting', false)
  }
  const monitors = await ctx.osInvoker.invoke('os.monitor.list', {}, { ...exec, callId: `${exec.callId}:wait-monitors` } as ToolRunContext)
  if (monitors.status !== 'success' || !object(monitors.data) || !Array.isArray(monitors.data.monitors)) {
    return brokerFailure('WAIT_COVERAGE_UNVERIFIED', 'Could not read current OS subscriptions; no wait was established', true)
  }
  const clock = await ctx.osInvoker.invoke('system.context.get', {}, { ...exec, callId: `${exec.callId}:wait-clock` } as ToolRunContext)
  const time = object(clock.data) && object(clock.data.time_locale) ? clock.data.time_locale.time : undefined
  const now = typeof time === 'string' ? Date.parse(time) : NaN
  if (clock.status !== 'success' || !Number.isFinite(now)) return brokerFailure('WAIT_CLOCK_UNVERIFIED', 'Could not verify the current device clock', true)
  const selected = monitors.data.monitors.filter((monitor): monitor is JsonObject => object(monitor)
    && monitorIds.includes(String(monitor.monitor_id)) && monitor.enabled === true
    && (monitor.expires_at == null || date(monitor.expires_at) > now)
    && (monitor.source !== 'time' || (monitor.last_hit_at == null && object(monitor.filter) && date(monitor.filter.deadline_at) > now)))
  const covered = new Set(selected.flatMap(monitor => ctx.osTasks.activation.monitorTasks(sessionId, String(monitor.monitor_id))))
  if (selected.length !== monitorIds.length || taskIds.some(id => !covered.has(id))) {
    return brokerFailure('WAIT_COVERAGE_UNVERIFIED', 'Each supplied task needs a live bound subscription; consumed or past deadlines cannot establish a future wait', false)
  }
  if (exec.signal.aborted) return brokerFailure('CALL_CANCELLED', 'Waiting was cancelled', false, 'cancelled')
  const events = sessionEvents(agent.session)
  const start = events.findLast(event => event.type === 'turn/start')
  if (start?.type === 'turn/start' && needsMonitorRecovery(events, start.data.turn)) {
    exec.deferContext(monitorRecoveryMessage())
    return brokerFailure('WAIT_MONITOR_RECONCILIATION_REQUIRED', 'Reconcile the observed subscription failure before ending this turn; a different successful monitor cannot establish the missing coverage', false)
  }
  // Android verification awaited above: validate every revision again before
  // persisting anything, in case notification triage updated a task meanwhile.
  if (taskIds.some(id => !patches.some(patch => patch.task_id === id) && ctx.osTasks.store.read(id).status !== 'waiting')) {
    return brokerFailure('WAIT_TASK_NOT_READY', 'A task changed while verifying subscriptions; inspect its current record', false)
  }
  const updated = ctx.osTasks.store.updateMany(sessionId, patches, sessionTaskInputs(agent.session))
  exec.concludeTurn()
  return { status: 'success', backend: 'OSNATIVE_EVENT_WAIT', data: {
    task_ids: taskIds, monitor_ids: monitorIds, trigger_state: 'scheduled',
    turn_concluded: true, responsibility_completed: false,
    subscription_presence_verified: true, observation_completeness_verified: false,
    wake_scope_unchanged: true,
    ...(updated.length ? { updated_tasks: updated.map(({ task_id, revision, status }) => ({ task_id, revision, status })) } : {}),
  } }
}

/** A verified explicit wait is already a silent end, not an omitted delivery. */
export function hasSuccessfulEventWait(events: readonly SessionEvent[], turn: number): boolean {
  const start = events.findLastIndex(event => event.type === 'turn/start' && event.data.turn === turn)
  if (start < 0) return false
  const calls = new Set<string>()
  for (const event of events.slice(start + 1)) {
    if (event.type === 'tool/call' && event.data.name === 'os_wait_for_event') calls.add(event.data.callId)
    if (event.type !== 'tool/result') continue
    for (const block of event.data.message.content) {
      if (block.type !== 'tool-result' || block.isError || !calls.has(block.toolCallId)) continue
      for (const content of block.content) {
        if (content.type !== 'text') continue
        try {
          const value: unknown = JSON.parse(content.text)
          if (object(value) && value.status === 'success' && value.backend === 'OSNATIVE_EVENT_WAIT'
            && object(value.data) && value.data.turn_concluded === true) return true
        } catch { /* An unreadable receipt cannot end a wait. */ }
      }
    }
  }
  return false
}

function ids(value: unknown): string[] | undefined {
  return Array.isArray(value) && value.length > 0 && value.length <= 32
    && value.every(id => typeof id === 'string' && id.length > 0 && id.length <= 100)
    && new Set(value).size === value.length ? value as string[] : undefined
}
function object(value: unknown): value is JsonObject { return value !== null && typeof value === 'object' && !Array.isArray(value) }
function date(value: unknown): number { return typeof value === 'number' ? value : typeof value === 'string' ? Date.parse(value) : NaN }
