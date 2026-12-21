import { createHash } from 'node:crypto'
import { observationMode } from './observation-mode.js'
import { Context, Service } from '@deepseek-ai/cordis'
import { appfunctionSurface, surfaceAllows } from './appfunction-surface.js'
import type { ImageAttachmentRef } from '@deepseek-ai/dsh-attachment'
import type { ContentBlock } from '@deepseek-ai/dsh-llm'
import type { JsonSchemaNode, ToolRunContext } from '@deepseek-ai/dsh-tools'
import z from '@deepseek-ai/schemastery'
import { AndroidOfflineError } from './link.js'
import {
  adaptCalendarFacadeResult,
  buildCalendarFacadeCall,
  type CalendarFacadeCall,
} from './calendar-facade.js'
import { isJsonValue, type JsonObject, type JsonValue } from './wire.js'
import { PROFILE_RESOLVE_CAPABILITY } from './profile-placeholders.js'
import { attachPaymentResultDelivery } from './payment-handoff.js'
import './link.js'
import './sessions.js'
import '@deepseek-ai/dsh-attachment'
import type {} from './authorization.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    osInvoker: AndroidToolInvoker
  }
}

export interface InvokerConfig {
  readonly callTimeoutMs?: number
  readonly maxImageBytes?: number
  readonly maxImagesPerResult?: number
  /** Automatically retry a retryable failure once inside the same tool execution. */
  readonly retryOnce?: boolean
}

export const InvokerConfig: z<InvokerConfig> = z.object({
  callTimeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(90_000),
  maxImageBytes: z.number().step(1).min(16 * 1024).max(2 * 1024 * 1024).default(300 * 1024),
  maxImagesPerResult: z.number().step(1).min(1).max(8).default(4),
  retryOnce: z.boolean().default(true),
})

/** Settle delay before retrying an ANDROID_OFFLINE failure; other retryable failures retry immediately. */
const OFFLINE_RETRY_DELAY_MS = 1_000

export const BROKER_RESULT_SCHEMA: JsonSchemaNode = {
  type: 'object',
  additionalProperties: true,
  properties: {
    status: {
      type: 'string',
      enum: [
        'success',
        'denied',
        'blocked',
        'failed',
        'cancelled',
        'timeout',
        'unknown_outcome',
        'user_action_required',
        'unavailable',
        'stale_observation',
        'not_found',
        'ambiguous',
      ],
    },
    data: { type: 'object', additionalProperties: true },
    error: {
      type: 'object',
      additionalProperties: false,
      properties: {
        code: { type: 'string' },
        message: { type: 'string' },
        retryable: { type: 'boolean' },
      },
      required: ['code', 'message', 'retryable'],
    },
    action_id: { type: 'string' },
    backend: { type: 'string' },
    audit_id: { type: 'string' },
  },
  required: ['status'],
}

/** One execution path for generic control tools and dynamically projected capabilities. */
export class AndroidToolInvoker extends Service {
  constructor(ctx: Context, readonly config: InvokerConfig) {
    super(ctx, 'osInvoker')
  }

  async invoke(capabilityId: string, args: JsonObject, exec: ToolRunContext): Promise<JsonObject> {
    const agent = exec.agent
    if (!this.ctx.osSessions.owns(agent)) {
      return brokerFailure('NO_ANDROID_SESSION', 'OS tools require a live Android-owned DeepSeekHarness Session', false)
    }
    const result = await this.invokeInSession(capabilityId, args, exec, String(agent.id))
    return await attachPaymentResultDelivery(this.ctx, result, exec)
  }

  /** Task closure is workspace-wide. The saved subscription Session is only its Android transport address. */
  async removeTaskMonitor(taskId: string, monitorId: string, exec: ToolRunContext): Promise<JsonObject> {
    if (!this.ctx.osSessions.owns(exec.agent)) return brokerFailure('NO_ANDROID_SESSION', 'Task cleanup requires a live Android Session', false)
    const binding = this.ctx.osTasks?.activation.closedTaskMonitors(taskId).find(row => row.monitor_id === monitorId)
    if (!binding) return brokerFailure('MONITOR_STILL_REQUIRED', 'Monitor is not an orphan of this closed task', false)
    const result = await this.invokeInSession('os.monitor.remove', { monitor_id: monitorId }, exec, binding.session_id)
    if (result.status === 'success') this.ctx.osTasks.activation.forget(binding.session_id, monitorId)
    return result
  }

  private async invokeInSession(capabilityId: string, args: JsonObject, exec: ToolRunContext, sessionId: string): Promise<JsonObject> {
    // Raw profile values go only to the runtime's AppFunction bridge, never to a model call.
    if (capabilityId === PROFILE_RESOLVE_CAPABILITY) return brokerFailure('CAPABILITY_RUNTIME_ONLY',
      'Profile values are not readable. Write {profile:field_name} in an App call argument instead.', false, 'denied')
    if (!surfaceAllows(capabilityId)) return brokerFailure('APPFUNCTION_OUTSIDE_SURFACE',
      'This AppFunction is outside the configured interface set. Use the App GUI.', false, 'denied')
    if (capabilityId === 'os.search_tools' && appfunctionSurface() !== 'all') {
      return this.ctx.osCapabilities.searchSurface(args)
    }
    if (observationMode() === 'text') {
      if (capabilityId === 'gui.screenshot' || capabilityId.startsWith('gui.screenshot.')) {
        return brokerFailure('IMAGE_INPUT_DISABLED', 'Text mode uses UI trees; screenshots are unavailable', false, 'unavailable')
      }
      if (capabilityId === 'gui.observe') args = { ...args, screenshot: 'none' }
      else if (GUI_ACTIONS.has(capabilityId)) args = { ...args, observe_screenshot: false }
    } else {
      // Hybrid mode loads pixels on demand: the UI tree comes back by default and a
      // screenshot only when the model asks for it (observe_screenshot=true,
      // gui_observe screenshot, or gui_screenshot), as visual-only content needs.
      if (capabilityId === 'gui.observe' && args.screenshot === undefined) args = { ...args, screenshot: 'none' }
      else if (GUI_ACTIONS.has(capabilityId) && args.observe_screenshot !== true) args = { ...args, observe_screenshot: false }
    }
    let result = await this.dispatch(capabilityId, args, exec, sessionId)
    if (needsFreshGuiObservation(result)) {
      return await this.withFreshGuiObservation(result, exec, sessionId)
    }
    if ((this.config.retryOnce ?? true) && isRetryableFailure(result) && !exec.signal.aborted) {
      if ((result.error as JsonObject).code === 'ANDROID_OFFLINE') {
        await abortableDelay(OFFLINE_RETRY_DELAY_MS, exec.signal)
      }
      if (!exec.signal.aborted) {
        const retried = await this.dispatch(capabilityId, args, exec, sessionId)
        result = isFailure(retried) ? markAutoRetried(retried) : retried
      }
    }
    return needsFreshGuiObservation(result)
      ? await this.withFreshGuiObservation(result, exec, sessionId)
      : result
  }

  private async withFreshGuiObservation(result: JsonObject, exec: ToolRunContext, sessionId: string): Promise<JsonObject> {
    const failure = { ...result, error: { ...(result.error as JsonObject), retryable: false } }
    if (exec.signal.aborted) return failure
    // Read the actual screen, including cross-App transitions. Never replay a
    // stale write, or hide its failure by returning the observation as success.
    const observation = await this.dispatch('gui.observe', { include_tree: true, screenshot: 'none' },
      { ...exec, callId: `${String(exec.callId)}:observe` } as ToolRunContext, sessionId)
    return { ...failure, data: {
      ...(isObject(result.data) ? result.data : {}),
      recovery_observation: observation,
      recovery_instruction: 'Inspect this current observation and choose a new action with its node handles. The failed action was not replayed.',
    } }
  }

  private async dispatch(
    capabilityId: string,
    args: JsonObject,
    exec: ToolRunContext,
    sessionId: string,
  ): Promise<JsonObject> {
    const permissionError = this.ctx.osAuthorization?.checkExecution(exec) ?? this.ctx.get('osIntentReview')?.checkExecution(exec)
    if (permissionError) return brokerFailure(permissionError, 'The current call has no valid runtime authorization', false, 'denied')
    let calendar: CalendarFacadeCall | undefined
    try {
      calendar = buildCalendarFacadeCall(capabilityId, args, sessionId, String(exec.callId))
    } catch (error: unknown) {
      return brokerFailure(
        'INVALID_ARGUMENTS',
        error instanceof Error ? error.message : String(error),
        false,
        'failed',
      )
    }
    if (calendar !== undefined) {
      const bridge = this.ctx.appfnBridge
      if (bridge === undefined) {
        return brokerFailure('CALENDAR_APPFUNCTION_FACADE_UNAVAILABLE', 'the Calendar AppFunction facade is not installed', false, 'unavailable')
      }
      const result = await bridge.executeSystemFacade(calendar.target, calendar.parameters, exec)
      return adaptCalendarFacadeResult(calendar, result)
    }
    return await this.callDevice(capabilityId, args, exec, sessionId)
  }

  private async callDevice(
    capabilityId: string,
    args: JsonObject,
    exec: ToolRunContext,
    agentId: unknown,
  ): Promise<JsonObject> {
    const timeoutMs = this.config.callTimeoutMs ?? 90_000
    const cancel = () => {
      void this.ctx.osAndroid.send('tool.cancel', {
        session_id: String(agentId),
        call_id: String(exec.callId),
        capability_id: capabilityId,
      }).catch(() => undefined)
    }
    exec.signal.addEventListener('abort', cancel, { once: true })
    try {
      const response = await this.ctx.osAndroid.request('tool.call', {
        session_id: String(agentId),
        call_id: String(exec.callId),
        capability_id: capabilityId,
        arguments: args,
      }, ['tool.result'], { signal: exec.signal, timeoutMs })
      if (response.body.session_id !== String(agentId) || response.body.call_id !== String(exec.callId)) {
        return brokerFailure('MISMATCHED_RESULT', 'Android returned a result for a different Session or call', false)
      }
      const result = response.body.result
      if (!isObject(result)) return brokerFailure('MALFORMED_RESULT', 'Android result must be an object', false)
      return await this.materializeImages(result, String(exec.callId))
    } catch (error: unknown) {
      if (exec.signal.aborted) return brokerFailure('CALL_CANCELLED', 'Android tool call was cancelled', true, 'cancelled')
      const offline = error instanceof AndroidOfflineError
      return brokerFailure(
        offline ? 'ANDROID_OFFLINE' : 'OUTCOME_UNKNOWN',
        offline ? 'Android OS adapter is offline' : (error instanceof Error ? error.message : String(error)),
        offline,
        offline ? 'failed' : 'unknown_outcome',
      )
    } finally {
      exec.signal.removeEventListener('abort', cancel)
    }
  }

  private async materializeImages(result: JsonObject, callId: string): Promise<JsonObject> {
    if (result.status !== 'success' || !isObject(result.data)) return result
    const data: JsonObject = { ...result.data }
    if (observationMode() === 'text') {
      const omitted = '_osa_image' in data || '_osa_images' in data || 'image_attachments' in data
      delete data._osa_image
      delete data._osa_images
      delete data.image_attachments
      return { ...result, data: { ...data, ...(omitted ? { image_input_disabled: true } : {}) } }
    }
    const rawImages: JsonObject[] = []
    if (isObject(data._osa_image)) rawImages.push(data._osa_image)
    if (Array.isArray(data._osa_images)) {
      for (const value of data._osa_images) {
        if (!isObject(value)) return brokerFailure('IMAGE_ADMISSION_FAILED', 'Android image list is malformed', false)
        rawImages.push(value)
      }
    }
    if (rawImages.length === 0) return result
    if (rawImages.length > (this.config.maxImagesPerResult ?? 4)) {
      return brokerFailure('IMAGE_ADMISSION_FAILED', 'Android returned too many images', false)
    }
    try {
      const attachments: JsonObject[] = []
      for (let index = 0; index < rawImages.length; index += 1) {
        const image = rawImages[index]!
        const mediaType = requireString(image, 'media_type')
        if (mediaType !== 'image/jpeg') throw new Error('only redacted JPEG images are accepted')
        const encoded = requireString(image, 'data_base64')
        if (!/^(?:[A-Za-z0-9+/]{4})*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?$/u.test(encoded)) {
          throw new Error('image is not canonical base64')
        }
        const bytes = Buffer.from(encoded, 'base64')
        if (bytes.byteLength === 0 || bytes.byteLength > (this.config.maxImageBytes ?? 300 * 1024)
          || bytes.toString('base64') !== encoded) {
          throw new Error('image exceeds the runtime admission envelope')
        }
        const digest = createHash('sha256').update(bytes).digest('hex')
        if (requireString(image, 'sha256') !== digest) throw new Error('image digest mismatch')
        const attachment = await this.ctx.attachments.saveImage({
          data: bytes,
          mediaType: 'image/jpeg',
          name: `android-${callId}-${index}.jpg`,
        })
        attachments.push(attachment as unknown as JsonObject)
      }
      delete data._osa_image
      delete data._osa_images
      data.image_attachments = attachments
      return { ...result, data }
    } catch (error: unknown) {
      return brokerFailure(
        'IMAGE_ADMISSION_FAILED',
        error instanceof Error ? error.message : String(error),
        false,
      )
    }
  }
}

const GUI_ACTIONS = new Set(['gui.click', 'gui.click.node', 'gui.set.text', 'gui.clear', 'gui.set.progress',
  'gui.scroll', 'gui.long.click', 'gui.tap', 'gui.back', 'gui.home', 'gui.recents', 'gui.swipe', 'gui.drag'])

/**
 * One line per accessibility node: `node_7 button [click] "Pay" desc="…" id=pay @x1,y1,x2,y2 ^node_2`.
 * Flags list only true states, so a node no longer spells out every false field.
 * The node handles stay exact; the model passes them back unchanged.
 */
export function compactUiTree(nodes: readonly JsonValue[]): string {
  return nodes.map(node => {
    if (!isObject(node)) return JSON.stringify(node)
    const flags = [
      node.clickable === true && 'click', node.editable === true && 'edit',
      node.checkable === true && (node.checked === true ? 'checked' : 'unchecked'),
      node.checkable !== true && node.checked === true && 'checked',
      node.selected === true && 'selected', node.scrollable === true && 'scroll',
      node.enabled === false && 'disabled',
    ].filter(Boolean)
    const parts = [String(node.node_handle ?? '?'), String(node.role ?? 'node')]
    if (flags.length) parts.push(`[${flags.join(',')}]`)
    if (typeof node.text === 'string' && node.text) parts.push(JSON.stringify(node.text))
    if (typeof node.description === 'string' && node.description) parts.push(`desc=${JSON.stringify(node.description)}`)
    if (typeof node.resource_id === 'string' && node.resource_id) parts.push(`id=${node.resource_id.split('/').pop()}`)
    if (Array.isArray(node.bounds)) parts.push(`@${node.bounds.join(',')}`)
    if (typeof node.parent_handle === 'string') parts.push(`^${node.parent_handle}`)
    if (Array.isArray(node.available_scroll_directions) && node.available_scroll_directions.length) {
      parts.push(`scroll=${node.available_scroll_directions.join('|')}`)
    }
    const known = new Set(['node_handle', 'role', 'clickable', 'editable', 'enabled', 'checkable', 'checked',
      'selected', 'scrollable', 'text', 'description', 'resource_id', 'bounds', 'parent_handle', 'available_scroll_directions'])
    for (const [key, extra] of Object.entries(node)) {
      if (!known.has(key) && extra !== false && extra !== null && extra !== '') parts.push(`${key}=${JSON.stringify(extra)}`)
    }
    return parts.join(' ')
  }).join('\n')
}

function compactObservation(data: JsonObject): JsonObject {
  if (!Array.isArray(data.nodes)) return data
  const { nodes, ...rest } = data
  return { ...rest, ui_tree: compactUiTree(nodes) }
}

/** Decode only the AppFunction transport's JSON envelope, never business lists. */
function unpackResultJson(data: JsonObject): JsonObject {
  const wrapped = data.result_json
  const text = typeof wrapped === 'string' ? wrapped
    : Array.isArray(wrapped) && wrapped.length === 1 && typeof wrapped[0] === 'string' ? wrapped[0] : undefined
  if (text === undefined) return data
  try {
    const parsed: JsonValue = JSON.parse(text)
    // Scalars may be user text or a transport error, rather than a JSON payload.
    if (parsed === null || typeof parsed !== 'object' || !safeJsonNumbers(parsed)) return data
    // Keep the envelope key and all siblings. Internal consumers still get the
    // original value; only the rendered, replayable tool message is normalized.
    return { ...data, result_json: parsed }
  } catch { return data }
}

function safeJsonNumbers(value: JsonValue): boolean {
  if (typeof value === 'number') return Number.isFinite(value) && (!Number.isInteger(value) || Number.isSafeInteger(value))
  if (value !== null && typeof value === 'object') return Object.values(value).every(safeJsonNumbers)
  return true
}

/** The model-facing copy: compact GUI lines and decoded AppFunction envelopes. */
export function modelFacingResult(value: JsonValue): JsonValue {
  if (!isObject(value) || !isObject(value.data)) return value
  let data = compactObservation(unpackResultJson(value.data))
  if (isObject(data.recovery_observation) && isObject(data.recovery_observation.data)) {
    data = { ...data, recovery_observation: { ...data.recovery_observation, data: compactObservation(data.recovery_observation.data) } }
  }
  return { ...value, data }
}

export function renderBrokerResult(value: JsonValue): ContentBlock[] {
  const blocks: ContentBlock[] = [{ type: 'text', text: JSON.stringify(modelFacingResult(value)) }]
  if (!isObject(value) || !isObject(value.data) || !Array.isArray(value.data.image_attachments)) return blocks
  for (const candidate of value.data.image_attachments) {
    if (isImageAttachmentRef(candidate)) {
      blocks.push({ type: 'image', attachment: candidate as unknown as ImageAttachmentRef })
    }
  }
  return blocks
}

export function brokerFailure(
  code: string,
  message: string,
  retryable: boolean,
  status: string = 'denied',
): JsonObject {
  return { status, error: { code, message, retryable } }
}

function isFailure(result: JsonObject): boolean {
  return result.status !== 'success' && isObject(result.error)
}

function isRetryableFailure(result: JsonObject): boolean {
  return isFailure(result) && (result.error as JsonObject).retryable === true
}

function needsFreshGuiObservation(result: JsonObject): boolean {
  return isFailure(result) && ['STALE_UI', 'SCROLL_DIRECTION_UNAVAILABLE', 'SCROLL_REJECTED', 'APP_NOT_FOREGROUND']
    .includes(String((result.error as JsonObject).code))
}

function markAutoRetried(result: JsonObject): JsonObject {
  const error = result.error as JsonObject
  return { ...result, error: { ...error, message: `[auto-retried once] ${String(error.message)}` } }
}

function abortableDelay(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise(resolve => {
    if (signal.aborted) {
      resolve()
      return
    }
    const onAbort = () => {
      clearTimeout(timer)
      resolve()
    }
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', onAbort)
      resolve()
    }, ms)
    signal.addEventListener('abort', onAbort, { once: true })
  })
}

function isImageAttachmentRef(value: JsonValue): value is JsonObject {
  return isObject(value)
    && typeof value.attachmentId === 'string' && value.attachmentId.length > 0
    // dsh-attachment may losslessly normalize an admitted JPEG to PNG before
    // returning the durable reference. Both formats are model-safe images.
    && (value.mediaType === 'image/jpeg' || value.mediaType === 'image/png')
    && typeof value.bytes === 'number' && Number.isSafeInteger(value.bytes) && value.bytes > 0
    && typeof value.width === 'number' && Number.isSafeInteger(value.width) && value.width > 0
    && typeof value.height === 'number' && Number.isSafeInteger(value.height) && value.height > 0
}

function requireString(object: JsonObject, field: string): string {
  const value = object[field]
  if (typeof value !== 'string' || value.length === 0) throw new Error(`${field} must be a non-empty string`)
  return value
}

function isObject(value: JsonValue | undefined): value is JsonObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
