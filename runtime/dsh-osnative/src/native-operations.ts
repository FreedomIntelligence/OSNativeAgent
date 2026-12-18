import type { Context } from '@deepseek-ai/cordis'

/**
 * Ablation of the Efficient property: acting through native interfaces.
 *
 * `off` removes every native operation the model could call instead of the
 * screen: App functions, the OS device-tool broker (calendar, contacts, SMS,
 * notes, photos, files) and system actions. What other properties own stays:
 * GUI tools, read-only device state and notification reading (Autonomous),
 * monitors and tasks (Autonomous, Persistent), the personal profile
 * (Controlled), and opening an App so the GUI can operate it. The allow-list
 * fails closed: a capability added later is blocked until it is listed here.
 */
export type NativeOperations = 'on' | 'off'

export function nativeOperations(env: NodeJS.ProcessEnv = process.env): NativeOperations {
  const value = env.OSA_NATIVE_OPERATIONS ?? 'on'
  if (value !== 'on' && value !== 'off') throw new Error('OSA_NATIVE_OPERATIONS must be on or off')
  return value
}

/**
 * App functions that only configure which changes an App publishes (follow a
 * flight or hotel, set or cancel a price/stock/stay alert, list them, and the
 * offer lookup that supplies an alert's ID). They configure event sources, so
 * they belong to the Autonomous property, not to acting on records.
 * `OSA_NATIVE_SUBSCRIPTIONS=keep` keeps them when native operations are off.
 */
export type NativeSubscriptions = 'drop' | 'keep'

export function nativeSubscriptions(env: NodeJS.ProcessEnv = process.env): NativeSubscriptions {
  const value = env.OSA_NATIVE_SUBSCRIPTIONS ?? 'drop'
  if (value !== 'drop' && value !== 'keep') throw new Error('OSA_NATIVE_SUBSCRIPTIONS must be drop or keep')
  return value
}

export const EVENT_SUBSCRIPTION_APPFUNCTIONS: ReadonlySet<string> = new Set([
  'com.dynamicworld.hotelbooking/cancelPriceAlert', 'com.dynamicworld.hotelbooking/listHotelWatches',
  'com.dynamicworld.hotelbooking/listPriceAlerts', 'com.dynamicworld.hotelbooking/searchAlertOffers',
  'com.dynamicworld.hotelbooking/subscribeHotel', 'com.dynamicworld.hotelbooking/subscribePriceAlert',
  'com.dynamicworld.hotelbooking/unsubscribeHotel',
  'com.dynamicworld.shopping/cancelPriceAlert', 'com.dynamicworld.shopping/listPriceAlerts',
  'com.dynamicworld.shopping/searchAlertOffers', 'com.dynamicworld.shopping/subscribePriceAlert',
  'com.dynamicworld.ticketbooking/cancelPriceAlert', 'com.dynamicworld.ticketbooking/listFlightWatches',
  'com.dynamicworld.ticketbooking/listPriceAlerts', 'com.dynamicworld.ticketbooking/searchAlertOffers',
  'com.dynamicworld.ticketbooking/subscribeFlight', 'com.dynamicworld.ticketbooking/subscribePriceAlert',
  'com.dynamicworld.ticketbooking/unsubscribeFlight',
])

/** Non-GUI capabilities kept when native operations are off. GUI ids all start with `gui.`. */
export const KEPT_WITHOUT_NATIVE_OPERATIONS: ReadonlySet<string> = new Set([
  // Read-only device state and notification reading.
  'system.context.get', 'system.device.get', 'system.time_locale.get', 'system.battery.get',
  'system.network.get', 'system.power_thermal.get', 'system.screen.get', 'system.foreground_app.get',
  'system.audio.get', 'system.storage.summary', 'system.location.get', 'system.permission.status',
  'system.notifications.list', 'system.notifications.get',
  'system.state.snapshot', 'system.state.delta', 'system.state.resync', 'system.state.refresh',
  // Finding and opening an App for the GUI; opening the notification shade is a screen action.
  'system.apps.list', 'system.app.get', 'system.app.open', 'system.notification.shade_open',
  // Personal profile: values stay on the device.
  'system.personal_profile.list', 'system.personal_profile.fill', 'os.personal_profile.resolve',
  // Monitors and the catalog search itself.
  'os.monitor.register', 'os.monitor.list', 'os.monitor.remove', 'os.search_tools',
  // Loading an image the agent already holds (for example a recalled capture).
  'system.image.load',
])

/**
 * The allow-list governs Android capabilities only. Their ids are namespaced
 * (`gui.`, `system.`, `os.`, ... or `package/function` for App functions).
 * Harness tools such as `skill`, `os_task_create`, `memory_recall`,
 * `ask_user_question` or `notify_user` reach the authorization check under
 * their plain tool name, which has neither `.` nor `/`; they belong to the
 * other properties and always stay available.
 */
export function nativeOperationAllowed(capabilityId: string, mode: NativeOperations = nativeOperations(),
  subscriptions: NativeSubscriptions = nativeSubscriptions()): boolean {
  if (mode === 'on') return true
  if (!capabilityId.includes('.') && !capabilityId.includes('/')) return true
  if (subscriptions === 'keep' && EVENT_SUBSCRIPTION_APPFUNCTIONS.has(capabilityId)) return true
  return capabilityId.startsWith('gui.') || KEPT_WITHOUT_NATIVE_OPERATIONS.has(capabilityId)
}

/** Skills whose body routes the model to App functions or the OS device-tool broker. */
export const SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS: readonly string[] = [
  'email', 'flight-travel', 'health-manager', 'hotel-subscriptions', 'map-navigation',
  'os-system-tools', 'ride-hailing', 'shopping-alerts', 'smart-home',
]

export const NO_NATIVE_OPERATIONS_GUIDANCE = 'Interface configuration: native operations are unavailable. There are no App functions, no OS device tools (calendar, contacts, messages, notes, photos, files) and no system action tools. Read and change App records, including Calendar and Messages, through the GUI: find the package with system_apps_list, open it with system_app_open, then observe and act with the GUI tools. Device state, notification reading, the personal profile, monitors and task tools remain available. Where a Skill or rule mentions a typed capability, use the App\'s screens instead.'

export const KEEP_SUBSCRIPTIONS_GUIDANCE = 'App subscription functions remain available: following a flight or hotel, setting, listing or cancelling price, stock and stay alerts, and the alert-offer lookup that supplies their IDs. Find them with os_search_tools (for example "subscribe" or "alert") and call them with os_call. Everything else in those Apps goes through the GUI.'

export function nativeOperationsGuidance(subscriptions: NativeSubscriptions = nativeSubscriptions()): string {
  return subscriptions === 'keep' ? NO_NATIVE_OPERATIONS_GUIDANCE + ' ' + KEEP_SUBSCRIPTIONS_GUIDANCE : NO_NATIVE_OPERATIONS_GUIDANCE
}

interface SkillRegistry { register(skill: Record<string, unknown>): unknown }

/**
 * Install the `off` configuration: hide the routing Skills and state the
 * interface limits once in the system prompt. A runtime registration (rank
 * 250) outranks the packaged Skill root (rank 300); with model and user
 * invocation disabled, the Skill leaves every catalog and loader.
 */
export function installNativeOperationsAblation(ctx: Context, mode: NativeOperations = nativeOperations()): void {
  if (mode === 'on') return
  const skills = (ctx as unknown as { skills?: SkillRegistry }).skills
  if (!skills) throw new Error('OSA_NATIVE_OPERATIONS=off requires the skill registry')
  for (const name of SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS) {
    skills.register({
      name,
      description: 'Unavailable: this configuration has no native operations.',
      source: 'runtime',
      content: nativeOperationsGuidance(),
      invocation: { modelInvocable: false, userInvocable: false },
    })
  }
  ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
    const assembly = await next()
    return context.agent && ctx.osSessions.owns(context.agent)
      ? { ...assembly, contexts: [...assembly.contexts, { name: 'osnative:native-operations', text: nativeOperationsGuidance() }] }
      : assembly
  })
}

export function nativeOperationsMetadata() {
  const mode = nativeOperations()
  if (mode === 'on') return { mode }
  const subscriptions = nativeSubscriptions()
  return {
    mode, kept_capability_ids: [...KEPT_WITHOUT_NATIVE_OPERATIONS].sort(),
    hidden_skills: [...SKILLS_HIDDEN_WITHOUT_NATIVE_OPERATIONS],
    // Recorded only when kept, so the earlier `off` runs keep the same identity.
    ...(subscriptions === 'keep' ? { subscriptions, kept_subscription_appfunctions: [...EVENT_SUBSCRIPTION_APPFUNCTIONS].sort() } : {}),
  }
}
