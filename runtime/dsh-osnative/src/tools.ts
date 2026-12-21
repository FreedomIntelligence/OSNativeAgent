import { Context } from '@deepseek-ai/cordis'
import { TASK_RECORD_TOOLS, taskLayer, WAIT_WITHOUT_TASKS_DESCRIPTION, WAIT_WITHOUT_TASKS_PARAMETERS, waitWithoutTasks } from './task-layer.js'
import { defineTool, validateJsonSchemaValue, type ToolRunContext } from '@deepseek-ai/dsh-tools'
import z from '@deepseek-ai/schemastery'
import { BROKER_RESULT_SCHEMA, brokerFailure, renderBrokerResult } from './invoker.js'
import { observationMode } from './observation-mode.js'
import { appfunctionSurface, surfaceAllows } from './appfunction-surface.js'
import { MONITOR_TOOL_CONTRACT, TASK_TOOL_CONTRACT } from './runtime-tool-contract.js'
import { TaskRecordError } from './tasks.js'
import { rollingRead, type RollingPollSpec } from './rolling-poll.js'
import { readSessionHistory } from './task-context.js'
import { registerPromptSection } from './prompt-sections.js'
import { parseDateTime } from './datetime.js'
import { waitForEvent } from './event-wait.js'
import { installEventWaitGuard } from './event-wait-guard.js'
import { monitorFilterError } from './monitor-filter.js'
import { monitorSourceError } from './event-sources.js'
import type { JsonObject, JsonValue } from './wire.js'
import { canonicalJson } from './wire.js'
import './invoker.js'
import './capabilities.js'
import './appfn-bridge.js'
import './image-retention.js'

export interface ToolsConfig {
  readonly callTimeoutMs?: number
}

export const ToolsConfig: z<ToolsConfig> = z.object({
  callTimeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(90_000),
})

const JSON_OUTPUT = {
  schema: { type: 'json' as const },
  render: (_args: unknown, value: JsonValue) => renderBrokerResult(value),
}

/** Stable control tools; Android projects the larger capability set dynamically. */
export class OsTools {
  constructor(private readonly ctx: Context, private readonly config: ToolsConfig) {
    installEventWaitGuard(ctx)
    registerPromptSection(ctx, 'osnative:phone')
    ctx.tools.register(defineTool({
      name: 'os_parse_datetime',
      description: 'Convert an explicit ISO-8601 datetime with UTC offset to Unix epoch milliseconds for Calendar or deadlines. Read the current phone clock to resolve relative dates first. This pure conversion does not read or change phone state.',
      parameters: { datetime: { type: 'string', required: true, description: 'YYYY-MM-DDTHH:mm:ss with Z or explicit ±HH:mm offset' } },
      output: JSON_OUTPUT,
      isConcurrencySafe: () => true,
      execute: async args => {
        try { return { status: 'success', backend: 'EXPLICIT_DATETIME_CONVERSION', data: parseDateTime(args.datetime) } }
        catch (error) { return brokerFailure('INVALID_DATETIME', error instanceof Error ? error.message : 'Invalid explicit datetime', false) }
      },
    }))
    const call = async (capabilityId: string, args: JsonObject, exec: Parameters<typeof ctx.osInvoker.invoke>[2]): Promise<JsonObject> => {
      if (!surfaceAllows(capabilityId)) return brokerFailure('APPFUNCTION_OUTSIDE_SURFACE',
        'This AppFunction is outside the configured interface set. Use the App GUI.', false, 'denied')
      if (capabilityId.startsWith('os.monitor.') && !ctx.osSessions?.owns(exec.agent)) return brokerFailure('NO_ANDROID_SESSION', 'Monitor access requires an Android-owned Session', false)
      if (capabilityId === 'os.monitor.register') {
        const invalidFilter = monitorFilterError(args)
        if (invalidFilter) return invalidFilter
        const unavailableSource = monitorSourceError(args)
        if (unavailableSource) return unavailableSource
      }
      const sessionId = String(exec.agent?.id)
      const deliveryStreamId = capabilityId === 'notify_user' ? ctx.osSessions?.clientDeliveryStreamId?.() : undefined
      // Without the task layer, monitors belong to the Session only and bind to no task.
      const activation = taskLayer() === 'on' ? ctx.osTasks?.activation : undefined
      let taskIds: string[] = []
      let pollSpec: RollingPollSpec | undefined
      let pollData: JsonObject | undefined
      let replaceId: string | undefined
      const attachPoll = (monitorId: string) => {
        if (!pollSpec || !pollData) return
        const evidence = ctx.osTasks.rolling.attach(sessionId, monitorId, taskIds, args, pollSpec, pollData)
        ctx.osTrajectory?.activation({ session_id: sessionId }, { stage: 'poll_registered',
          activation_mode: ctx.osTasks.rolling.mode, ...evidence })
      }
      if (capabilityId === 'os.monitor.register' && args.replace_monitor_id !== undefined && !activation) {
        return brokerFailure('INVALID_MONITOR_REPLACEMENT', 'Replacement requires the durable task-binding service', false)
      }
      if (capabilityId === 'os.monitor.register' && activation) {
        try { taskIds = activation.registrationTasks(sessionId, args.task_ids) }
        catch (error) { return brokerFailure('INVALID_TASK_BINDING', String(error), false) }
        try {
          pollSpec = ctx.osTasks.rolling?.spec(args)
          if (pollSpec) {
            if (taskIds.length === 0) throw new Error('rolling_poll needs an open task binding')
            args = { ...args, one_shot: true }
            pollData = await rollingRead(ctx, exec.agent!, pollSpec, `${exec.callId}:rolling-baseline`, exec.signal)
          }
        } catch (error) { return brokerFailure('INVALID_ROLLING_POLL', String(error), false) }
        replaceId = typeof args.replace_monitor_id === 'string' ? args.replace_monitor_id : undefined
        const live = await ctx.osInvoker.invoke('os.monitor.list', {}, { ...exec, callId: `${exec.callId}:registration-readback` } as ToolRunContext)
        if (live.status !== 'success' || !isObject(live.data) || !Array.isArray(live.data.monitors)) {
          return brokerFailure('MONITOR_READBACK_FAILED', 'Could not confirm existing subscriptions before registration; retry after the read becomes available', true)
        }
        const monitors = live.status === 'success' && isObject(live.data) && Array.isArray(live.data.monitors)
          ? live.data.monitors.filter(isObject) : []
        const bindingMatches = (monitor: JsonObject) => canonicalJson([...activation.monitorTasks(sessionId, String(monitor.monitor_id))].sort()) === canonicalJson([...taskIds].sort())
        if (replaceId && !monitors.some(monitor => monitor.monitor_id === replaceId && bindingMatches(monitor))) {
          return brokerFailure('INVALID_MONITOR_REPLACEMENT', 'Read the current monitors; replacement must identify a live monitor with the same task binding', false)
        }
        const duplicate = monitors.find(monitor => monitor.enabled === true && (monitor.source !== 'time' || monitor.last_hit_at == null)
          && bindingMatches(monitor) && monitorSignature(monitor) === monitorSignature(args)
          && canonicalJson((ctx.osTasks.rolling?.plan(String(monitor.monitor_id)) ?? null) as JsonValue)
            === canonicalJson((pollSpec ?? null) as JsonValue))
        if (duplicate && (!replaceId || replaceId === duplicate.monitor_id)) {
          attachPoll(String(duplicate.monitor_id))
          return { status: 'success', backend: 'OS_SCHEDULED', data: { ...duplicate, task_ids: taskIds, reused: true, trigger_state: 'scheduled',
            ...(pollSpec ? { rolling_poll: pollSpec as unknown as JsonObject } : {}) } }
        }
      }
      const androidArgs = { ...args }
      if (capabilityId === 'os.monitor.register') delete androidArgs.task_ids
      if (capabilityId === 'os.monitor.register') delete androidArgs.replace_monitor_id
      if (capabilityId === 'os.monitor.register') delete androidArgs.rolling_poll
      const bridge = ctx.appfnBridge
      if ((capabilityId === 'os.search_tools' || capabilityId.includes('/'))
        && ctx.osCapabilities?.status().ready !== true) {
        return Promise.resolve(brokerFailure('CAPABILITY_CATALOG_NOT_READY',
          'The Android capability catalog has not been accepted; tool routing is unavailable.', true))
      }
      const effectiveArgs = capabilityId === 'os.search_tools' && bridge?.config.enabled === true
        ? {
            ...androidArgs,
            include_bridgeable_appfunctions: true,
            bridge_allow_side_effects: bridge.sideEffectsAllowed(),
          }
        : androidArgs
      if (capabilityId === 'os.search_tools' && appfunctionSurface() !== 'all') {
        return ctx.osCapabilities.searchSurface(effectiveArgs)
      }
      const descriptor = ctx.osCapabilities?.list().find(candidate => candidate.capabilityId === capabilityId)
      // Projection exclusions only suppress duplicate first-class tool schemas.
      // A capability advertised by os_search_tools as ADB_SHELL_BRIDGE/available
      // must still take that same bridge route when invoked through os_call.
      if (descriptor !== undefined && bridge !== undefined && bridge.canExecute(descriptor)) {
        return bridge.execute(descriptor, effectiveArgs, exec)
      }
      let result: JsonObject
      try { result = await ctx.osInvoker.invoke(capabilityId, effectiveArgs, exec) }
      catch (error) {
        if (deliveryStreamId !== undefined) ctx.osSessions?.recordClientDelivery?.(sessionId, String(exec.callId), {
          status: 'failed', error: { code: 'NOTIFICATION_RESULT_UNAVAILABLE' },
        }, deliveryStreamId)
        throw error
      }
      if (result.status === 'success' && activation && result.data !== null && typeof result.data === 'object' && !Array.isArray(result.data)) {
        if (capabilityId === 'os.monitor.register' && typeof result.data.monitor_id === 'string') {
          try {
            activation.bind(sessionId, result.data.monitor_id, taskIds)
            attachPoll(result.data.monitor_id)
          }
          catch {
            const cleanup = await ctx.osInvoker.invoke('os.monitor.remove', { monitor_id: result.data.monitor_id },
              { ...exec, callId: `${String(exec.callId)}:binding-cleanup:${result.data.monitor_id}` } as ToolRunContext)
            return { ...brokerFailure('TASK_BINDING_NOT_PERSISTED', 'Monitor task binding could not be persisted; inspect cleanup and reconcile monitors before retrying.', false), monitor_id: result.data.monitor_id, monitor_cleanup: cleanup }
          }
          if (replaceId && replaceId !== result.data.monitor_id) {
            // Establish and persist new coverage before removing the old watch.
            const cleanup = await ctx.osInvoker.invoke('os.monitor.remove', { monitor_id: replaceId },
              { ...exec, callId: `${exec.callId}:replace:${replaceId}` } as ToolRunContext)
            let removed = cleanup.status === 'success' && isObject(cleanup.data) && cleanup.data.removed === true
            if (!removed) {
              // A one-shot old watch can be consumed while replacement is in
              // progress. Only a fresh read can establish that it is absent.
              const current = await ctx.osInvoker.invoke('os.monitor.list', {},
                { ...exec, callId: `${exec.callId}:replacement-readback` } as ToolRunContext)
              removed = current.status === 'success' && isObject(current.data) && Array.isArray(current.data.monitors)
                && !current.data.monitors.some(monitor => isObject(monitor) && monitor.monitor_id === replaceId)
            }
            if (!removed) {
              return { ...brokerFailure('MONITOR_REPLACEMENT_INCOMPLETE', 'New coverage exists but old monitor removal is unverified; reconcile with os_monitor_list', false),
                data: { monitor_id: result.data.monitor_id, previous_monitor_id: replaceId }, monitor_cleanup: cleanup }
            }
            activation.forget(sessionId, replaceId)
            ctx.osTasks.rolling?.forget(replaceId)
          }
          return { ...result, data: { ...result.data, task_ids: taskIds, trigger_state: 'scheduled',
            ...(pollSpec ? { rolling_poll: pollSpec as unknown as JsonObject } : {}) } }
        }
        if (capabilityId === 'os.monitor.list' && Array.isArray(result.data.monitors)) {
          return { ...result, data: { ...result.data, monitors: result.data.monitors.map(monitor =>
            monitor !== null && typeof monitor === 'object' && !Array.isArray(monitor)
              ? { ...monitor, task_ids: activation.monitorTasks(sessionId, String(monitor.monitor_id)),
                ...(ctx.osTasks.rolling?.plan(String(monitor.monitor_id))
                  ? { rolling_poll: ctx.osTasks.rolling.plan(String(monitor.monitor_id)) as unknown as JsonObject } : {}) } : monitor) } }
        }
        if (capabilityId === 'os.monitor.remove' && typeof args.monitor_id === 'string') {
          activation.forget(sessionId, args.monitor_id)
          ctx.osTasks.rolling?.forget(args.monitor_id)
        }
      }
      if (deliveryStreamId !== undefined) ctx.osSessions?.recordClientDelivery?.(sessionId, String(exec.callId), result, deliveryStreamId)
      return result
    }

    ctx.tools.register(defineTool({
      name: 'os_search_tools',
      description: 'Search capabilities currently exposed through the Android OS broker and installed apps. Use this before os_call when the exact capability id is unknown.',
      parameters: {
        query: { type: 'string', required: true, description: 'What capability or result is needed.' },
        package_name: { type: 'string', description: 'Optional Android provider package filter.' },
        side_effect: { type: 'string', enum: ['any', 'none', 'reversible', 'irreversible'], default: 'any' },
        include_unavailable: { type: 'boolean', default: false },
        limit: { type: 'integer', description: 'Maximum compact matches to return (default 5, maximum 10).' },
      },
      output: JSON_OUTPUT,
      timeoutMs: this.config.callTimeoutMs ?? 90_000,
      isConcurrencySafe: () => true,
      execute: async (args, exec) => await call('os.search_tools', args as JsonObject, exec),
    }))

    ctx.tools.register(defineTool({
      name: 'os_call',
      description: 'Invoke one exact capability through the Android OS broker. Android rechecks provider identity, permission, policy, user-presence requirements, and records the decision in its audit log.',
      parameters: {
        capability_id: { type: 'string', required: true },
        arguments: { type: 'object', additionalProperties: true, required: true },
      },
      output: JSON_OUTPUT,
      timeoutMs: this.config.callTimeoutMs ?? 90_000,
      execute: async (args, exec) => await call(
        args.capability_id,
        args.arguments as JsonObject,
        exec,
      ),
    }))

    ctx.tools.register(defineTool({
      name: 'os_recall_images',
      description: 'View up to four historical images already observed in this Session, using their exact attachment_id values. Recall before/after images together for comparison when older images were omitted from context. This returns the original captures, not current App or device state.',
      parameters: {
        attachment_ids: { type: 'array', items: { type: 'string' }, required: true, description: 'One to four distinct attachment_id values from this Session’s image results or omission placeholders.' },
      },
      output: JSON_OUTPUT,
      isConcurrencySafe: () => true,
      execute: async (args, exec) => {
        if (!ctx.osSessions?.owns(exec.agent)) {
          return brokerFailure('NO_ANDROID_SESSION', 'Image recall requires a live Android-owned Session', false)
        }
        if (exec.signal.aborted) return brokerFailure('CANCELLED', 'Image recall cancelled', false)
        if (observationMode() === 'text') return brokerFailure('IMAGE_INPUT_DISABLED', 'Historical images are unavailable in text mode', false, 'unavailable')
        const ids = args.attachment_ids
        if (!Array.isArray(ids) || ids.length < 1 || ids.length > 4 || new Set(ids).size !== ids.length
          || ids.some(id => typeof id !== 'string' || id.length === 0 || id.length > 256)) {
          return brokerFailure('INVALID_ARGUMENTS', 'Supply one to four distinct attachment_id values', false)
        }
        const images = ctx.osImageRetention?.recall(exec.agent.session, ids)
        if (images === undefined) {
          return brokerFailure('IMAGE_NOT_IN_SESSION', 'At least one image was not observed in this Session; use the original App image tool for a new observation', false)
        }
        return {
          status: 'success',
          backend: 'SESSION_ATTACHMENT_STORE',
          data: { historical: true, image_attachments: images as unknown as JsonValue },
        }
      },
    }))

    for (const tool of MONITOR_TOOL_CONTRACT.tools) {
      ctx.tools.register({
        name: tool.name,
        description: tool.description,
        parameters: tool.parameters,
        output: { schema: BROKER_RESULT_SCHEMA, render: (_args, value) => renderBrokerResult(value) },
        timeoutMs: this.config.callTimeoutMs ?? 90_000,
        isConcurrencySafe: () => tool.side_effect === 'none',
        execute: async (args, exec) => {
          const errors = validateJsonSchemaValue(tool.parameters, args)
          if (errors.length > 0) return brokerFailure('INVALID_ARGUMENTS', errors.join('; ').slice(0, 512), false)
          return await call(tool.capability_id, args as JsonObject, exec)
        },
      })
    }

    const withoutTasks = taskLayer() === 'off'
    if (withoutTasks) {
      ctx.tools.register({
        name: 'os_wait_for_event', description: WAIT_WITHOUT_TASKS_DESCRIPTION, parameters: WAIT_WITHOUT_TASKS_PARAMETERS as never,
        output: { schema: BROKER_RESULT_SCHEMA, render: (_args, value) => renderBrokerResult(value) },
        execute: async (args, exec) => {
          const errors = validateJsonSchemaValue(WAIT_WITHOUT_TASKS_PARAMETERS as never, args)
          if (errors.length > 0) return brokerFailure('INVALID_ARGUMENTS', errors.join('; ').slice(0, 512), false)
          return await waitWithoutTasks(ctx, args as JsonObject, exec)
        },
      })
    }
    for (const tool of TASK_TOOL_CONTRACT.tools) {
      // Without the task layer there are no task records, and waiting takes its task-free form above.
      if (withoutTasks && (TASK_RECORD_TOOLS.has(tool.name) || tool.name === 'os_wait_for_event')) continue
      ctx.tools.register({
        name: tool.name, description: tool.description, parameters: tool.parameters,
        output: { schema: BROKER_RESULT_SCHEMA, render: (_args, value) => renderBrokerResult(value) },
        isConcurrencySafe: () => tool.side_effect === 'none',
        execute: async (args, exec) => {
          if (!ctx.osSessions?.owns(exec.agent)) return brokerFailure('NO_ANDROID_SESSION', 'Task access requires an Android-owned Session', false)
          if (exec.signal.aborted) return brokerFailure('CANCELLED', 'Task operation cancelled', false)
          const errors = validateJsonSchemaValue(tool.parameters, args)
          if (errors.length > 0) return brokerFailure('INVALID_ARGUMENTS', errors.join('; ').slice(0, 512), false)
          try {
            if (tool.name === 'os_wait_for_event') return await waitForEvent(ctx, args as JsonObject, exec)
            if (tool.name === 'os_session_read') return { status: 'success', backend: 'SESSION_JOURNAL', data: readSessionHistory(exec.agent.session, args as JsonObject) }
            const result = ctx.osTasks.execute(tool.name, args as JsonObject, String(exec.agent.id), String(exec.callId))
            if (tool.name === 'os_task_update' && ['completed', 'cancelled'].includes(String((args as JsonObject).status))) {
              const cleanup = []
              const taskId = String((args as JsonObject).task_id)
              for (const { monitor_id: monitorId } of ctx.osTasks.activation.closedTaskMonitors(taskId)) {
                try { cleanup.push(await ctx.osInvoker.removeTaskMonitor(taskId, monitorId,
                  { ...exec, callId: `${String(exec.callId)}:task-cleanup:${monitorId}` } as ToolRunContext)) }
                catch { cleanup.push({ ...brokerFailure('MONITOR_CLEANUP_FAILED', 'Task is closed; reread its revision and repeat the closure update to retry cleanup.', true), monitor_id: monitorId }) }
              }
              return { ...result, monitor_cleanup: cleanup }
            }
            return result
          } catch (error: unknown) {
            return brokerFailure(error instanceof TaskRecordError ? error.code : 'TASK_STORE_UNAVAILABLE',
              error instanceof TaskRecordError ? error.message : 'Task record could not be persisted or read', false)
          }
        },
      })
    }

    ctx.tools.register(defineTool({
      name: 'notify_user',
      description: 'Send a concise non-blocking Android notification to the user. Use this for required delivery from a background event-wakeup turn; ordinary assistant text in that Session is not user delivery. This does not wait for or collect a reply; use ask_user_question when an answer is required. It does not grant authority.',
      parameters: {
        message: { type: 'string', required: true },
        importance: { type: 'string', enum: ['low', 'normal', 'high'], default: 'normal' },
      },
      output: JSON_OUTPUT,
      timeoutMs: this.config.callTimeoutMs ?? 90_000,
      execute: async (args, exec) => await call('notify_user', args as JsonObject, exec),
    }))
  }
}

function isObject(value: unknown): value is JsonObject { return value !== null && typeof value === 'object' && !Array.isArray(value) }
function monitorSignature(value: JsonObject): string {
  const filter = isObject(value.filter) ? { ...value.filter } : {}
  const epoch = (date: JsonValue | undefined): JsonValue => {
    if (typeof date === 'string') {
      const numeric = Number(date), parsed = date.trim() && Number.isFinite(numeric) ? numeric : Date.parse(date)
      if (Number.isFinite(parsed)) return parsed
    }
    return date ?? null
  }
  if ('deadline_at' in filter) filter.deadline_at = epoch(filter.deadline_at)
  return canonicalJson({ source: value.source ?? null, event_type: value.event_type ?? null,
    package_name: value.package_name || null, filter, one_shot: value.one_shot ?? false,
    expires_at: epoch(value.expires_at) })
}
