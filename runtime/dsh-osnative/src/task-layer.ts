import type { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { brokerFailure } from './invoker.js'
import type { JsonObject } from './wire.js'

/**
 * Ablation of the Persistent property: keeping each delegation as a task
 * across sessions until it ends.
 *
 * `off` replaces the task layer with the claw-style single session that
 * OpenClaw and MobileClaw use: every user message and every event goes to one
 * long Session; there are no task records, no per-delegation Sessions, no
 * routing back to the owning delegation, no task context on wake-up (so no
 * wake-time folding either; ordinary compaction still applies) and no task
 * closing. Monitors are bound to the Session only. Cross-session memory,
 * native interfaces, pushed events and checks stay.
 */
export type TaskLayer = 'on' | 'off'

export function taskLayer(env: NodeJS.ProcessEnv = process.env): TaskLayer {
  const value = env.OSA_TASK_LAYER ?? 'on'
  if (value !== 'on' && value !== 'off') throw new Error('OSA_TASK_LAYER must be on or off')
  return value
}

/** Task record tools; os_session_read stays, and os_wait_for_event gets a task-free form. */
export const TASK_RECORD_TOOLS: ReadonlySet<string> = new Set(['os_task_create', 'os_task_list', 'os_task_read', 'os_task_update'])

export const WAIT_WITHOUT_TASKS_PARAMETERS = {
  type: 'object',
  properties: {
    monitor_ids: {
      type: 'array', minItems: 1, maxItems: 32, items: { type: 'string' },
      description: 'Live monitors registered by this Session that will wake it for the remaining work.',
    },
  },
  required: ['monitor_ids'],
  additionalProperties: false,
} as const

export const WAIT_WITHOUT_TASKS_DESCRIPTION = 'End this turn when the remaining work depends only on future events. Supply the live monitors of this Session that will wake it; each must be enabled, unexpired and, for a time check, still in the future. Call it last, after your other calls have returned.'

export const NO_TASK_LAYER_GUIDANCE = 'Session configuration: there are no task records. Every user message and every event comes to this one conversation, so keep track of the user\'s delegations, their constraints and what you have done in this conversation, and use memory_recall for earlier sessions. Ignore any Skill or rule text about tasks, task_ids or os_task_* tools: those tools do not exist here. Monitors belong to this conversation; when a delegation ends, remove the monitors it no longer needs with os_monitor_remove. When the remaining work depends only on future events, end the turn with os_wait_for_event(monitor_ids).'

interface SkillRegistry { register(skill: Record<string, unknown>): unknown }

export function installTaskLayerAblation(ctx: Context, mode: TaskLayer = taskLayer()): void {
  if (mode === 'on') return
  const skills = (ctx as unknown as { skills?: SkillRegistry }).skills
  if (!skills) throw new Error('OSA_TASK_LAYER=off requires the skill registry')
  skills.register({
    name: 'task-management',
    description: 'Unavailable: this configuration has no task records.',
    source: 'runtime',
    content: NO_TASK_LAYER_GUIDANCE,
    invocation: { modelInvocable: false, userInvocable: false },
  })
  ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
    const assembly = await next()
    return context.agent && ctx.osSessions.owns(context.agent)
      ? { ...assembly, contexts: [...assembly.contexts, { name: 'osnative:task-layer', text: NO_TASK_LAYER_GUIDANCE }] }
      : assembly
  })
}

/** End the turn after verifying that the supplied monitors of this Session can still wake it. */
export async function waitWithoutTasks(ctx: Context, args: JsonObject, exec: ToolRunContext): Promise<JsonObject> {
  const agent = exec.agent
  if (!agent || !ctx.osSessions.owns(agent)) return brokerFailure('NO_ANDROID_SESSION', 'Waiting requires an Android-owned Session', false)
  const ids = args.monitor_ids
  if (!Array.isArray(ids) || ids.length < 1 || ids.length > 32 || ids.some(id => typeof id !== 'string' || !id)
    || new Set(ids).size !== ids.length) return brokerFailure('INVALID_ARGUMENTS', 'Supply 1–32 distinct monitor_ids', false)
  const monitors = await ctx.osInvoker.invoke('os.monitor.list', {}, { ...exec, callId: `${exec.callId}:wait-monitors` } as ToolRunContext)
  if (monitors.status !== 'success' || !object(monitors.data) || !Array.isArray(monitors.data.monitors)) {
    return brokerFailure('WAIT_COVERAGE_UNVERIFIED', 'Could not read current OS subscriptions; no wait was established', true)
  }
  const clock = await ctx.osInvoker.invoke('system.context.get', {}, { ...exec, callId: `${exec.callId}:wait-clock` } as ToolRunContext)
  const time = object(clock.data) && object(clock.data.time_locale) ? clock.data.time_locale.time : undefined
  const now = typeof time === 'string' ? Date.parse(time) : NaN
  if (clock.status !== 'success' || !Number.isFinite(now)) return brokerFailure('WAIT_CLOCK_UNVERIFIED', 'Could not verify the current device clock', true)
  const live = monitors.data.monitors.filter((monitor): monitor is JsonObject => object(monitor)
    && ids.includes(String(monitor.monitor_id)) && monitor.enabled === true
    && (monitor.expires_at == null || date(monitor.expires_at) > now)
    && (monitor.source !== 'time' || (monitor.last_hit_at == null && object(monitor.filter) && date(monitor.filter.deadline_at) > now)))
  if (live.length !== ids.length) {
    return brokerFailure('WAIT_COVERAGE_UNVERIFIED', 'Each supplied monitor must be live; consumed or past deadlines cannot establish a future wait', false)
  }
  if (exec.signal.aborted) return brokerFailure('CALL_CANCELLED', 'Waiting was cancelled', false, 'cancelled')
  exec.concludeTurn()
  // Same receipt shape as the task wait, so a verified wait still counts as a silent end.
  return { status: 'success', backend: 'OSNATIVE_EVENT_WAIT', data: {
    task_ids: [], monitor_ids: ids, trigger_state: 'scheduled', turn_concluded: true,
    responsibility_completed: false, subscription_presence_verified: true, observation_completeness_verified: false,
  } }
}

export function taskLayerMetadata() {
  const mode = taskLayer()
  return mode === 'on' ? { mode } : {
    mode, sessions: 'single', task_record_tools: false, wake_task_context: false, memory: true,
  }
}

function object(value: unknown): value is JsonObject { return value !== null && typeof value === 'object' && !Array.isArray(value) }
function date(value: unknown): number { return typeof value === 'number' ? value : typeof value === 'string' ? Date.parse(value) : NaN }
