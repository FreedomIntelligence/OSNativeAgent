import type { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import type { JsonObject, JsonValue } from './wire.js'

function isObject(value: JsonValue | undefined): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

/**
 * A payment screen puts the confirmation in front of the user. The payment App
 * reports the outcome as a notification, so the OS subscribes the Session that
 * opened the screen to it and the work continues when the user has acted.
 */
export async function attachPaymentResultDelivery(ctx: Context, result: JsonObject, exec: ToolRunContext): Promise<JsonObject> {
  const data = result.data
  if (result.status !== 'success' || !isObject(data) || !isObject(data.payment_screen)) return result
  const screen = data.payment_screen
  const packageName = typeof screen.package === 'string' && screen.package ? screen.package : undefined
  if (!packageName) return result
  const sessionId = String(exec.agent?.id)
  const taskIds = (ctx.osTasks?.store.list() ?? [])
    .filter(task => task.session_id === sessionId)
    .map(task => task.task_id)
    .sort()
  const delivery = taskIds.length === 0 || !exec.agent
    ? {
        status: 'needs_task',
        note: `The payment App reports the outcome as a notification from ${packageName}. To continue after the user acts, record this work as a task, register a notification monitor for that package bound to it and end the turn with os_wait_for_event.`,
      }
    : await subscribe(ctx, exec, packageName, taskIds)
  return { ...result, data: { ...data, payment_screen: { ...screen, result_delivery: delivery } } }
}

async function subscribe(ctx: Context, exec: ToolRunContext, packageName: string, taskIds: string[]): Promise<JsonObject> {
  const agent = exec.agent
  try {
    if (!agent) throw new Error('no Session')
    const registered = await ctx.tools.execute({
      name: 'os_monitor_register',
      arguments: { source: 'notification', event_type: 'changed', package_name: packageName, task_ids: taskIds },
      agent,
      signal: exec.signal,
      callId: `${String(exec.callId)}:payment-result` as never,
    })
    const value = registered.isError ? undefined : registered.value as JsonValue
    const monitorId = isObject(value) && value.status === 'success' && isObject(value.data) && typeof value.data.monitor_id === 'string'
      ? value.data.monitor_id : undefined
    if (monitorId) {
      return {
        status: 'subscribed',
        monitor_id: monitorId,
        task_ids: taskIds,
        note: 'The payment App notifies this Session when the user pays or declines. End the turn with os_wait_for_event using these task_ids and monitor_id, then check the order and continue from the result.',
      }
    }
  } catch {}
  return {
    status: 'unavailable',
    note: `Automatic result delivery could not be arranged. Register a notification monitor for ${packageName} bound to the task before ending the turn.`,
  }
}
