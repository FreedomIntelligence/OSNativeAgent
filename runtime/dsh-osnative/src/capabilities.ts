import { createHash } from 'node:crypto'
import { Context, Service } from '@deepseek-ai/cordis'
import {
  assertObjectJsonSchema,
  type ObjectJsonSchema,
  type ToolDefinition,
} from '@deepseek-ai/dsh-tools'
import z from '@deepseek-ai/schemastery'
import {
  BROKER_RESULT_SCHEMA,
  brokerFailure,
  renderBrokerResult,
} from './invoker.js'
import { ADB_SHELL_BRIDGE } from './appfn-bridge.js'
import { surfaceAllows, surfaceMetadata, searchSurfaceCatalog } from './appfunction-surface.js'
import { nativeOperationsMetadata } from './native-operations.js'
import { eventSourcesMetadata } from './event-sources.js'
import { taskLayerMetadata } from './task-layer.js'
import { CALENDAR_PROVIDER_PACKAGE } from './calendar-facade.js'
import { canonicalJson, type JsonObject, type JsonValue, type WireFrame } from './wire.js'
import './invoker.js'
import './appfn-bridge.js'
import './link.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osCapabilities: CapabilityProjectionService
  }

  interface Events {
    /** The accepted Android capability snapshot, and therefore the direct tool set, changed. */
    'os-capabilities/change'(): void
  }
}

/**
 * Basic GUI fallback capabilities stay visible across transient unavailability.
 */
const CORE_GUI_TOOLS: readonly string[] = [
  'gui.observe',
  'gui.screenshot',
  'gui.click',
  'gui.tap',
  'gui.set.text',
  'gui.back',
  'gui.scroll',
]

/** Default high-frequency tools; projection.coreTools can explicitly override this list. */
export const DEFAULT_CORE_TOOLS: readonly string[] = [
  ...CORE_GUI_TOOLS,
  'system.context.get',
  'system.personal_profile.list',
  'system.location.get',
  'system.notifications.list',
  // App labels are user-facing and package names are runtime facts.  Keep the
  // dynamic launcher inventory visible so the model can discover a GUI-only
  // installed app before opening it; never bake benchmark package names into
  // the prompt or a scenario adapter.
  'system.apps.list',
  'system.app.get',
  'system.app.open',
  // Artifact-producing app/system tools need a reliable no-UI consumption path.
  'system.image.load',
  // Keep the frozen, read-only schema getters stable across model requests.
  // Their empty input schemas are cheap, avoid capability-id guessing, and let
  // the 24 child schemas remain lazily disclosed by domain without rewriting
  // the request tool header after the system Skill is loaded.
  'os.device_tools.get_alarm_tool_schema.v1',
  'os.device_tools.get_calendar_tool_schema.v1',
  'os.device_tools.get_collection_tool_schema.v1',
  'os.device_tools.get_contact_tool_schema.v1',
  'os.device_tools.get_device_file_tool_schema.v1',
  'os.device_tools.get_note_tool_schema.v1',
  'os.device_tools.get_photo_tool_schema.v1',
  // One frozen dispatcher keeps all 24 compatibility children usable without
  // projecting every child or relying on the model to synthesize a child id.
  'os.device_tools.call_device_tool.v1',
]

export interface ProjectionModeConfig {
  /**
   * `core` (default) projects only the small high-frequency core list below as
   * first-class tools; every other capability stays discoverable through
   * os_search_tools and callable through os_call. `full` restores the previous
   * behavior of projecting every first-class-available capability. Core GUI
   * descriptors remain visible in either mode during transient unavailability.
   */
  readonly mode?: 'core' | 'full'
  /** Capability ids projected as first-class tools in `core` mode; replaces the default list when set. */
  readonly coreTools?: string[]
}

export const ProjectionModeConfig: z<ProjectionModeConfig> = z.object({
  mode: z.union([z.const('core'), z.const('full')]).default('core'),
  coreTools: z.array(z.string()).default([...DEFAULT_CORE_TOOLS]),
})

export interface ProjectionConfig {
  readonly maxCapabilities?: number
  readonly directToolTimeoutMs?: number
  readonly projection?: ProjectionModeConfig
}

export const ProjectionConfig: z<ProjectionConfig> = z.object({
  maxCapabilities: z.number().step(1).min(16).max(2_048).default(512),
  directToolTimeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(90_000),
  projection: ProjectionModeConfig.default({}),
})

export interface CapabilityDescriptor {
  readonly capabilityId: string
  readonly toolName: string
  readonly displayName: string
  readonly description: string
  readonly modelInputSchema: ObjectJsonSchema
  readonly providerOutputSchema: JsonObject
  readonly backend: string
  readonly availability: string
  readonly unavailableReason?: string
  readonly sideEffect: string
  readonly sensitivity: string
  readonly requiresUserPresence: boolean
  readonly providerPackage?: string
  readonly raw: JsonObject
}

interface Binding {
  readonly descriptor: CapabilityDescriptor
  readonly fingerprint: string
  readonly definition: ToolDefinition
  readonly dispose: () => void
}

const RESERVED_TOOL_NAMES = new Set([
  'os_search_tools',
  'os_recall_images',
  'os_call',
  'os_monitor_register',
  'os_monitor_remove',
  'os_monitor_list',
  'os_wait_for_event',
  'ask_user_question',
  'notify_user',
])

/** Projects Android's complete capability snapshot into first-class DSH tools. */
export class CapabilityProjectionService extends Service {
  private readonly bindings = new Map<string, Binding>()
  private catalog: CapabilityDescriptor[] = []
  private snapshotId = ''
  private lastError: string | null = null

  constructor(ctx: Context, readonly config: ProjectionConfig) {
    super(ctx, 'osCapabilities')
    ctx.effect(() => ctx.osAndroid.onFrame('tools.snapshot', frame => this.replace(frame)), 'osCapabilities.snapshot()')
    ctx.effect(() => ctx.osAndroid.onFrame('hello', () => {
      this.snapshotId = ''
      this.catalog = []
      this.lastError = null
      void ctx.osAndroid.send('tools.refresh', {
        current_snapshot_id: this.snapshotId,
      }).catch(() => undefined)
    }), 'osCapabilities.refresh()')
    ctx.effect(() => () => {
      for (const binding of this.bindings.values()) binding.dispose()
      this.bindings.clear()
      this.catalog = []
    }, 'osCapabilities.bindings()')
  }

  list(): CapabilityDescriptor[] {
    return [...this.catalog]
      .sort((left, right) => left.toolName.localeCompare(right.toolName))
  }

  searchSurface(args: JsonObject): JsonObject {
    return searchSurfaceCatalog(this.catalog, args, descriptor =>
      this.ctx.appfnBridge?.canExecute(descriptor) ?? false)
  }

  status() {
    const required = [...CORE_GUI_TOOLS, 'system.apps.list', 'system.app.open']
    const missing = required.filter(id => ![...this.bindings.values()].some(binding =>
      binding.descriptor.capabilityId === id && this.ctx.tools.get(binding.descriptor.toolName) !== undefined))
    const unavailable = required.filter(id => this.catalog.find(d => d.capabilityId === id)?.availability !== 'available')
    return {
      ready: this.snapshotId.length > 0 && this.catalog.length > 0 && this.lastError === null,
      snapshot_id: this.snapshotId || null,
      capability_count: this.catalog.length,
      appfunction_surface: surfaceMetadata(),
      native_operations: nativeOperationsMetadata(),
      event_sources: eventSourcesMetadata(),
      task_layer: taskLayerMetadata(),
      appfunction_count: this.catalog.filter(d => d.capabilityId.includes('/')).length,
      last_error: this.lastError,
      gui_fallback: {
        protocol: 'osnative.gui-preflight.v1',
        ready: missing.length === 0 && unavailable.length === 0 && this.lastError === null,
        required_capability_ids: required,
        missing_direct_capabilities: missing,
        unavailable_capabilities: unavailable,
      },
    }
  }

  /** AppFunctions that are globally registered for the configured bridge. */
  projectedAppFunctions(): CapabilityDescriptor[] {
    return [...this.bindings.values()]
      .map(binding => binding.descriptor)
      .filter(descriptor => this.ctx.appfnBridge?.shouldProject(descriptor) ?? false)
      .sort((left, right) => left.toolName.localeCompare(right.toolName))
  }

  private async replace(frame: WireFrame): Promise<void> {
    const snapshotId = optionalString(frame.body.snapshot_id) ?? ''
    try {
      if (snapshotId.length === 0) throw new Error('snapshot_id must be a non-empty string')
      if (!Array.isArray(frame.body.capabilities)) throw new Error('capabilities must be an array')
      if (frame.body.capabilities.length > (this.config.maxCapabilities ?? 512)) {
        throw new Error('capability snapshot exceeds the configured maximum')
      }
      // Calendar AppFunctions are an internal provider behind the single OS
      // Calendar facade. Filter here as well as in the Android broker so a
      // stale pre-upgrade Agent snapshot cannot expose duplicate model tools.
      const descriptors = frame.body.capabilities
        .map(parseDescriptor)
        .filter(descriptor => descriptor.providerPackage !== CALENDAR_PROVIDER_PACKAGE)
        .filter(descriptor => surfaceAllows(descriptor.capabilityId))
      const byName = new Map<string, CapabilityDescriptor>()
      const ids = new Set<string>()
      for (const descriptor of descriptors) {
        if (byName.has(descriptor.toolName)) throw new Error(`duplicate tool name ${descriptor.toolName}`)
        if (ids.has(descriptor.capabilityId)) throw new Error(`duplicate capability id ${descriptor.capabilityId}`)
        byName.set(descriptor.toolName, descriptor)
        ids.add(descriptor.capabilityId)
      }
      const projected = new Map([...byName].filter(([, descriptor]) => this.isProjectable(descriptor)))
      this.install(projected)
      this.catalog = descriptors
      this.snapshotId = snapshotId
      this.lastError = null
      this.ctx.emit('os-capabilities/change')
      await this.reply(frame, true, {
        snapshot_id: snapshotId,
        catalog_tool_count: descriptors.length,
        projected_tool_count: projected.size,
      })
    } catch (error: unknown) {
      this.lastError = error instanceof Error ? error.message : String(error)
      await this.reply(frame, false, {
        snapshot_id: snapshotId,
        reason: error instanceof Error ? error.message : String(error),
      })
    }
  }

  private install(next: Map<string, CapabilityDescriptor>): void {
    const fingerprints = new Map([...next].map(([name, descriptor]) => [name, descriptorFingerprint(descriptor)]))
    const changing = new Set<string>()
    for (const [name, binding] of this.bindings) {
      if (fingerprints.get(name) !== binding.fingerprint) changing.add(name)
    }
    for (const name of next.keys()) {
      if (!this.bindings.has(name)) changing.add(name)
    }

    const removed: Binding[] = []
    for (const name of changing) {
      const binding = this.bindings.get(name)
      if (binding === undefined) continue
      binding.dispose()
      this.bindings.delete(name)
      removed.push(binding)
    }

    const added: Binding[] = []
    try {
      for (const name of changing) {
        const descriptor = next.get(name)
        if (descriptor === undefined) continue
        const definition = this.definition(descriptor)
        const binding: Binding = {
          descriptor,
          fingerprint: fingerprints.get(name)!,
          definition,
          dispose: this.ctx.tools.register(definition),
        }
        this.bindings.set(name, binding)
        added.push(binding)
      }
    } catch (error: unknown) {
      for (const binding of added.reverse()) {
        binding.dispose()
        this.bindings.delete(binding.descriptor.toolName)
      }
      for (const binding of removed) {
        const restored: Binding = { ...binding, dispose: this.ctx.tools.register(binding.definition) }
        this.bindings.set(restored.descriptor.toolName, restored)
      }
      throw error
    }
  }

  private isProjectable(descriptor: CapabilityDescriptor): boolean {
    // The AppFunctions bridge keeps its own projection decision in every mode.
    if (this.ctx.appfnBridge?.shouldProject(descriptor) ?? false) return true
    const coreTools = this.config.projection?.coreTools ?? DEFAULT_CORE_TOOLS
    const selected = (this.config.projection?.mode ?? 'core') === 'full'
      || coreTools.includes(descriptor.capabilityId)
    // Accessibility can disconnect between snapshots. Keep the declared GUI
    // fallback callable so Android can check live state and return an actual
    // failure (or recover), instead of turning a transient outage into a missing
    // tool. This does not expose blocked builds or bypass Android policy.
    const unavailableGui = CORE_GUI_TOOLS.includes(descriptor.capabilityId)
      && descriptor.availability === 'unavailable'
    return selected && (isFirstClassAvailability(descriptor.availability) || unavailableGui)
  }

  private definition(descriptor: CapabilityDescriptor): ToolDefinition {
    const service = this
    const bridged = this.ctx.appfnBridge?.shouldProject(descriptor) ?? false
    const availability = bridged
      ? ' Current runtime path: available through the configured AppFunctions shell bridge.'
      : descriptor.availability === 'available'
        ? ''
        : CORE_GUI_TOOLS.includes(descriptor.capabilityId) && descriptor.availability === 'unavailable'
          ? ` Last catalog availability: unavailable${descriptor.unavailableReason === undefined ? '' : ` (${descriptor.unavailableReason})`}. Android checks current state on invocation; use gui_observe to check recovery before a GUI action. If it fails, report the returned obstacle.`
          : ` Current availability: ${descriptor.availability}${descriptor.unavailableReason === undefined ? '' : ` (${descriptor.unavailableReason})`}.`
    return {
      name: descriptor.toolName,
      description: [
        conciseDescription(descriptor.description),
        bridged
          ? `Android AppFunction: ${descriptor.capabilityId}. Backend: ${ADB_SHELL_BRIDGE}. Invoked through Android's AppFunctionManagerService as the shell identity.`
          : `Android capability: ${descriptor.capabilityId}. Backend: ${descriptor.backend}.`,
        `Side effect: ${descriptor.sideEffect}. Sensitivity: ${descriptor.sensitivity}.`,
        descriptor.requiresUserPresence ? 'Android may require the user in a trusted foreground surface.' : '',
        availability,
      ].filter(Boolean).join(' '),
      parameters: descriptor.modelInputSchema as unknown as Record<string, unknown>,
      output: {
        schema: BROKER_RESULT_SCHEMA,
        render: (_args, value) => renderBrokerResult(value),
      },
      timeoutMs: this.config.directToolTimeoutMs ?? 90_000,
      // Only read-only capabilities (side_effect 'none' in the Android catalog)
      // opt in to parallel tool-call groups; never model-visible.
      isConcurrencySafe: () => descriptor.sideEffect === 'none',
      execute: async (args, exec) => {
        if (!isObject(args)) return brokerFailure('INVALID_ARGUMENTS', 'tool arguments must be an object', false)
        if (bridged) return await service.ctx.appfnBridge.execute(descriptor, args, exec)
        return await service.ctx.osInvoker.invoke(descriptor.capabilityId, args, exec)
      },
    }
  }

  private async reply(request: WireFrame, accepted: boolean, detail: JsonObject): Promise<void> {
    await this.ctx.osAndroid.send('tools.snapshot.ack', {
      request_message_id: request.message_id,
      accepted,
      ...detail,
    })
  }
}

/**
 * Keep the complete Android catalog discoverable through os_search_tools/os_call,
 * Normally omit tools that cannot execute in the current device state.
 * Core GUI tools have a narrow exception in isProjectable for live-state checks.
 */
export function isFirstClassAvailability(availability: string): boolean {
  return availability === 'available' || availability === 'user_action_required'
}

function parseDescriptor(value: JsonValue): CapabilityDescriptor {
  if (!isObject(value)) throw new Error('capability descriptor must be an object')
  const capabilityId = boundedString(value, 'capability_id', 1, 240)
  const toolName = boundedString(value, 'tool_name', 1, 64)
  if (!/^[A-Za-z0-9_-]+$/u.test(toolName)) throw new Error(`invalid model tool name ${toolName}`)
  if (RESERVED_TOOL_NAMES.has(toolName)) throw new Error(`capability tool name ${toolName} is reserved`)
  const input = isObject(value.model_input_schema)
    ? value.model_input_schema
    : isObject(value.input_schema) ? value.input_schema : undefined
  if (input === undefined) throw new Error(`${toolName} has no object input schema`)
  assertObjectJsonSchema(input)
  const output = isObject(value.output_schema) ? value.output_schema : {}
  const unavailableReason = optionalString(value.unavailable_reason)
  const providerPackage = optionalString(value.provider_package)
  return {
    capabilityId,
    toolName,
    displayName: boundedString(value, 'display_name', 1, 160),
    description: boundedString(value, 'description', 1, 4_096),
    modelInputSchema: input as ObjectJsonSchema,
    providerOutputSchema: output,
    backend: boundedString(value, 'backend', 1, 80),
    availability: boundedString(value, 'availability', 1, 80),
    ...(unavailableReason === undefined ? {} : { unavailableReason }),
    sideEffect: boundedString(value, 'side_effect', 1, 40),
    sensitivity: sensitivityString(value.sensitivity),
    requiresUserPresence: value.requires_user_presence === true,
    ...(providerPackage === undefined ? {} : { providerPackage }),
    raw: value,
  }
}

function descriptorFingerprint(descriptor: CapabilityDescriptor): string {
  return createHash('sha256').update(canonicalJson(descriptor.raw)).digest('hex')
}

function boundedString(object: JsonObject, field: string, minimum: number, maximum: number): string {
  const value = object[field]
  if (typeof value !== 'string' || value.length < minimum || value.length > maximum) {
    throw new Error(`${field} must contain ${minimum}..${maximum} characters`)
  }
  return value
}

function optionalString(value: JsonValue | undefined): string | undefined {
  return typeof value === 'string' && value.length > 0 ? value : undefined
}

function conciseDescription(value: string): string {
  return value.length <= 480 ? value : `${value.slice(0, 477)}...`
}

function sensitivityString(value: JsonValue | undefined): string {
  if (typeof value === 'string' && value.length > 0 && value.length <= 160) return value
  if (Array.isArray(value) && value.length <= 16
    && value.every(item => typeof item === 'string' && item.length > 0 && item.length <= 40)) {
    return value.join(',') || 'NONE'
  }
  throw new Error('sensitivity must be a bounded string or string array')
}

function isObject(value: unknown): value is JsonObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
    && Object.values(value).every(isJsonValue)
}

function isJsonValue(value: unknown): value is JsonValue {
  if (value === null || typeof value === 'string' || typeof value === 'boolean') return true
  if (typeof value === 'number') return Number.isFinite(value)
  if (Array.isArray(value)) return value.every(isJsonValue)
  return typeof value === 'object' && value !== null && Object.values(value).every(isJsonValue)
}
