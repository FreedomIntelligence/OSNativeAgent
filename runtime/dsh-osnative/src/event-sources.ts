import type { Context } from '@deepseek-ai/cordis'
import { EVENT_SUBSCRIPTION_APPFUNCTIONS } from './native-operations.js'
import type { JsonObject } from './wire.js'

/**
 * Ablation of the Proactive (autonomous) property: noticing changes as they
 * happen and telling which call for action.
 *
 * `time` removes pushed changes. App, notification and device monitors are
 * refused, App follow/alert functions are unavailable (they only make an App
 * publish changes), and the background journal is off, so notification text
 * never arrives with a wake-up. What remains is the agent's own scheduled
 * checks (`source=time`), after which it reads App state and the notification
 * shade itself. Native interfaces, the task layer and checks are unchanged.
 */
export type EventSources = 'all' | 'time'

export function eventSources(env: NodeJS.ProcessEnv = process.env): EventSources {
  const value = env.OSA_EVENT_SOURCES ?? 'all'
  if (value !== 'all' && value !== 'time') throw new Error('OSA_EVENT_SOURCES must be all or time')
  return value
}

/** Follow/alert functions only; the offer lookup is a plain read and stays. */
export const SUBSCRIPTION_ONLY_APPFUNCTIONS: ReadonlySet<string> = new Set(
  [...EVENT_SUBSCRIPTION_APPFUNCTIONS].filter(id => !id.endsWith('/searchAlertOffers')))

export function eventSourceCapabilityAllowed(capabilityId: string, mode: EventSources = eventSources()): boolean {
  return mode === 'all' || !SUBSCRIPTION_ONLY_APPFUNCTIONS.has(capabilityId)
}

/** A monitor registration this configuration refuses, or undefined. */
export function monitorSourceError(args: JsonObject, mode: EventSources = eventSources()): JsonObject | undefined {
  if (mode === 'all' || args.source === 'time') return undefined
  return {
    status: 'denied',
    error: {
      code: 'EVENT_SOURCE_UNAVAILABLE',
      message: 'This configuration delivers no App, notification or device events. Only time checks (source=time with filter.deadline_at) can wake a task: schedule explicit checks and re-read the state yourself when they fire.',
      retryable: false,
    },
  }
}

export const NO_EVENT_SOURCES_GUIDANCE = 'Event configuration: changes are not delivered to you. Apps, notifications and device conditions cannot wake a task, and App follow or alert functions are unavailable. Only time checks wake a task: os_monitor_register with source=time and a future filter.deadline_at. For every responsibility that depends on a future change, schedule checks at intervals that fit the task, and on each check re-read the relevant App records and the notification shade (system_notifications_list) yourself before deciding. Schedule the next check before you wait again.'

export function installEventSourcesAblation(ctx: Context, mode: EventSources = eventSources()): void {
  if (mode === 'all') return
  ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
    const assembly = await next()
    return context.agent && ctx.osSessions.owns(context.agent)
      ? { ...assembly, contexts: [...assembly.contexts, { name: 'osnative:event-sources', text: NO_EVENT_SOURCES_GUIDANCE }] }
      : assembly
  })
}

export function eventSourcesMetadata() {
  const mode = eventSources()
  return mode === 'all' ? { mode } : {
    mode, monitor_sources: ['time'], background_journal: false,
    blocked_subscription_appfunctions: [...SUBSCRIPTION_ONLY_APPFUNCTIONS].sort(),
  }
}
