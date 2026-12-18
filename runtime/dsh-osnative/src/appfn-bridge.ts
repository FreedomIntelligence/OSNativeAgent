import { execFile } from 'node:child_process'
import { createHash } from 'node:crypto'
import { Context, Service } from '@deepseek-ai/cordis'
import { surfaceAllows } from './appfunction-surface.js'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import z from '@deepseek-ai/schemastery'
import { brokerFailure } from './invoker.js'
import { maskProfileValues, profileFieldsIn, resolveProfileValues, substituteProfile } from './profile-placeholders.js'
import type { JsonObject, JsonValue } from './wire.js'
import './sessions.js'

declare module '@deepseek-ai/cordis' {
  interface Context {
    appfnBridge: AppfnBridgeService
  }
}

export interface AppfnBridgeConfig {
  readonly enabled?: boolean
  readonly serial?: string
  readonly adbPath?: string
  /** Reconnect only an explicitly configured device-local ADB transport. */
  readonly adbAutoConnect?: boolean
  readonly timeoutMs?: number
  readonly identityProbeTimeoutMs?: number
  readonly identityProbeAttempts?: number
  /**
   * How the compiled remote shell command is executed. `adb` (default) spawns
   * the host adb client, preserving the computer-side workflow. `su` runs the
   * same command locally on the device through the userdebug su binary; this is
   * the on-device deployment mode where no adb client exists.
   */
  readonly executor?: 'adb' | 'su'
  readonly suPath?: string
  /**
   * Dev/benchmark escape hatch only. The bridge has no confirmation gate, so
   * side-effecting AppFunctions are rejected unless this is explicitly set.
   */
  readonly allowSideEffects?: boolean
  /**
   * Capabilities kept in Android's catalog but not projected through this
   * development bridge. This is useful for superseded compatibility schemas:
   * direct device/provision checks can keep using them without presenting two
   * equivalent tool contracts to the model.
   */
  readonly excludeCapabilityIds?: string[]
}

/** OSA_APPFN_BRIDGE_EXEC selects the on-device executor; adb stays the default. */
function defaultBridgeExecutor(): 'adb' | 'su' {
  const value = process.env.OSA_APPFN_BRIDGE_EXEC
  if (value === undefined || value.trim() === '') return 'adb'
  if (value === 'adb' || value === 'su') return value
  throw new Error('OSA_APPFN_BRIDGE_EXEC must be adb or su')
}

export const AppfnBridgeConfig: z<AppfnBridgeConfig> = z.object({
  enabled: z.boolean().default(false),
  serial: z.string(),
  adbPath: z.string().default('adb'),
  adbAutoConnect: z.boolean().default(process.env.OSA_RUNTIME_MODE === 'ondevice'),
  timeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(45_000),
  identityProbeTimeoutMs: z.number().step(1).min(1_000).max(30_000).default(10_000),
  identityProbeAttempts: z.number().step(1).min(1).max(3).default(3),
  executor: z.union([z.const('adb'), z.const('su')]).default(defaultBridgeExecutor()),
  suPath: z.string().default(process.env.OSA_APPFN_BRIDGE_SU_PATH ?? '/system/xbin/su'),
  allowSideEffects: z.boolean().default(false),
  excludeCapabilityIds: z.array(z.string()).default([]),
})

/** Backend label for AppFunctions invoked through Android's shell identity. */
export const ADB_SHELL_BRIDGE = 'ADB_SHELL_BRIDGE'

/** Minimal descriptor shape the bridge needs; avoids an import cycle with capabilities.ts. */
export interface AppfnDescriptorLike {
  readonly capabilityId: string
  readonly backend: string
  readonly availability: string
  readonly sideEffect: string
  readonly providerPackage?: string
}

export interface SystemFacadeAppFunctionTarget {
  readonly packageName: string
  readonly functionId: string
}

/** Package names and AppFunction ids are interpolated into one remote shell command. */
const SAFE_REMOTE_TOKEN = /^[A-Za-z0-9_.#-]+$/u

/** Closed runtime-owned aliases; never populated from a model or benchmark manifest. */
const SYSTEM_FACADE_TARGETS = new Set([
  'com.dynamicworld.calendar/osnative.calendar.query_events.v1',
  'com.dynamicworld.calendar/osnative.calendar.create_event.v1',
  'com.dynamicworld.calendar/osnative.calendar.update_event.v1',
  'com.dynamicworld.calendar/osnative.calendar.delete_event.v1',
])

/** AppFunctionException codes confirmed from `cmd app_function`; extend as new codes are observed. */
const APPFN_ERROR_CODES: Readonly<Record<number, string>> = {
  1003: 'APP_FUNCTION_NOT_FOUND',
}

export function isBridgeableAppFunction(descriptor: AppfnDescriptorLike): boolean {
  return descriptor.backend === 'ANDROID_APPFUNCTIONS' && descriptor.availability === 'blocked_build'
}

/** POSIX single-quote escaping; the remote side re-parses this one string. */
export function shellQuote(value: string): string {
  return `'${value.replaceAll(`'`, `'"'"'`)}'`
}

export function splitAppfnCapabilityId(
  capabilityId: string,
): { packageName: string; functionId: string } | undefined {
  const slash = capabilityId.indexOf('/')
  if (slash <= 0 || slash === capabilityId.length - 1) return undefined
  return { packageName: capabilityId.slice(0, slash), functionId: capabilityId.slice(slash + 1) }
}

export function buildExecuteCommand(packageName: string, functionId: string, args: JsonObject): string {
  return `cmd app_function execute-app-function --package ${packageName} --function ${functionId} --parameters ${shellQuote(JSON.stringify(args))}`
}

const SHELL_IDENTITY_MARKER = 'OSNATIVE_ADB_SHELL_IDENTITY_REQUIRED'

/** Verify the actual remote shell before either AppFunction entry point runs. */
export function guardShellCommand(remote: string): string {
  return `osnative_uid=$(id -u) || { echo ${SHELL_IDENTITY_MARKER} >&2; exit 125; }; [ "$osnative_uid" = 2000 ] || { echo ${SHELL_IDENTITY_MARKER} >&2; exit 125; }; ${remote}`
}

interface AdbShellIdentity {
  readonly uid: string | null
  readonly ready: boolean
  readonly error: 'ADB_SHELL_IDENTITY_REQUIRED' | 'ADB_TRANSPORT_UNAVAILABLE' | null
  readonly probeError?: JsonObject
}

class AdbProbeError extends Error {
  constructor(readonly detail: JsonObject, readonly retryable: boolean) { super('ADB transport probe failed') }
}

const EXTRA_ACTION_TARGETS = new Set([
  'com.dynamicworld.shopping/osnative.shopping.cart.add.v1',
  'com.dynamicworld.shopping/osnative.shopping.cart.set_quantity.v1',
  'com.dynamicworld.shopping/osnative.shopping.coupon.claim.v1',
  'com.dynamicworld.shopping/osnative.shopping.checkout.select_coupons.v1',
  'com.dynamicworld.sms/osnative.messages.send.v1',
  'org.osnative.notes/osnative.notes.create.v1',
  'org.osnative.notes/osnative.notes.append.v1',
  'org.osnative.alarm/osnative.alarm.create.v1',
  'org.osnative.alarm/osnative.alarm.modify.v1',
  'org.osnative.alarm/osnative.alarm.delete.v1',
  'org.osnative.collections/osnative.collections.add.v1',
  'org.osnative.collections/osnative.collections.delete.v1',
])

export function bridgeActionId(sessionId: string, callId: string, capabilityId: string): string {
  const digest = createHash('sha256').update(JSON.stringify([sessionId, callId, capabilityId])).digest('hex').slice(0, 32)
  return `action-${digest.slice(0, 8)}-${digest.slice(8, 12)}-${digest.slice(12, 16)}-${digest.slice(16, 20)}-${digest.slice(20)}`
}

export function buildExtrasExecuteCommand(packageName: string, functionId: string, args: JsonObject, sessionId: string, actionId: string): string {
  const envelope = JSON.stringify({ package: packageName, function: functionId, parameters: args, session_id: sessionId, action_id: actionId })
  return `CLASSPATH="$(pm path org.osnative.agent | head -n 1 | cut -d: -f2-)" app_process /system/bin org.osnative.agent.appfunctions.ShellAppFunctionBridge ${shellQuote(envelope)}`
}

/**
 * Runs `blocked_build` ANDROID_APPFUNCTIONS capabilities through Android's
 * privileged AppFunctions entry points. The default executor is the host adb
 * client (`adb shell cmd app_function`), a host-side transport into Android's
 * real AppFunctionManagerService. The on-device executor (`su`) runs the same
 * compiled command locally as root on a userdebug image. Results retain the
 * bridge backend and caller identity so benchmark trajectories can distinguish
 * this path from calls made by the Agent APK identity.
 */
export class AppfnBridgeService extends Service {
  private connecting: Promise<void> | undefined

  constructor(ctx: Context, readonly config: AppfnBridgeConfig) {
    super(ctx, 'appfnBridge')
    if (config.adbAutoConnect && (config.executor ?? 'adb') === 'adb'
      && !/^127\.0\.0\.1:[0-9]{1,5}$/u.test(config.serial ?? '')) {
      throw new Error('adbAutoConnect requires a device-local 127.0.0.1:port target')
    }
  }

  private adb(args: string[], signal?: AbortSignal): Promise<string> {
    return new Promise((resolve, reject) => {
      execFile(this.config.adbPath ?? 'adb', args, {
        timeout: this.config.identityProbeTimeoutMs ?? 10_000, maxBuffer: 16_384,
        ...(signal ? { signal } : {}),
      }, (error, stdout, stderr) => {
        if (error !== null) {
          const code = 'code' in error ? error.code : undefined
          const diagnostic = `${error.message}\n${stderr}`.toLowerCase()
          const reason = error.killed === true ? 'timeout'
            : signal?.aborted ? 'cancelled'
            : diagnostic.includes('offline') ? 'device_offline'
            : diagnostic.includes('unauthorized') ? 'device_unauthorized'
            : diagnostic.includes('not found') ? 'device_not_found'
            : diagnostic.includes('cannot connect') || diagnostic.includes('connection') ? 'connection_failed'
            : 'probe_failed'
          reject(new AdbProbeError({
            code: typeof code === 'string' || typeof code === 'number' ? code : null,
            killed: error.killed === true, signal: error.signal ?? null,
            reason, timeout_ms: this.config.identityProbeTimeoutMs ?? 10_000,
          }, !signal?.aborted && !['ENOENT', 'EACCES', 'EINVAL'].includes(String(code))))
        }
        else resolve(String(stdout).trim())
      })
    })
  }

  private async ensureConnection(): Promise<void> {
    if (!this.config.adbAutoConnect || (this.config.executor ?? 'adb') !== 'adb') return
    if (this.connecting !== undefined) return this.connecting
    const serial = this.config.serial!
    this.connecting = (async () => {
      if (await this.adb(['-s', serial, 'get-state']).catch(() => '') === 'device') return
      await this.adb(['connect', serial])
      // adb connect may exit successfully while reporting a failed connection.
      if (await this.adb(['-s', serial, 'get-state']) !== 'device') {
        throw new Error('device-local ADB target is not online')
      }
    })()
    try { await this.connecting } finally { this.connecting = undefined }
  }

  private async probeShellIdentity(serial: string, signal?: AbortSignal): Promise<AdbShellIdentity> {
    const limit = this.config.identityProbeAttempts ?? 3
    for (let attempt = 1; attempt <= limit; attempt++) {
      try {
        const value = await this.adb(['-s', serial, 'shell', 'id', '-u'], signal)
        const uid = /^[0-9]+$/u.test(value) ? value : null
        // An observed wrong identity is a rejection, not a transport retry.
        return { uid, ready: uid === '2000', error: uid === '2000' ? null : 'ADB_SHELL_IDENTITY_REQUIRED' }
      } catch (error) {
        if (!(error instanceof AdbProbeError) || !error.retryable || attempt === limit || signal?.aborted) {
          return { uid: null, ready: false, error: 'ADB_TRANSPORT_UNAVAILABLE', probeError: {
            ...(error instanceof AdbProbeError ? error.detail : { reason: 'probe_failed' }), attempts: attempt,
          } }
        }
        await new Promise(resolve => setTimeout(resolve, 100 * attempt))
      }
    }
    throw new Error('Identity probe retry limit must be positive')
  }

  async status(): Promise<JsonObject> {
    let ready: boolean | null = null
    let error: string | null = null
    let uid: string | null = null
    if (this.config.enabled && (this.config.executor ?? 'adb') === 'adb') {
      if (!this.config.serial) {
        ready = false
        error = 'BRIDGE_SERIAL_REQUIRED'
      } else {
        try {
          await this.ensureConnection()
          const identity = await this.probeShellIdentity(this.config.serial)
          uid = identity.uid
          ready = identity.ready
          error = identity.error
        }
        catch { ready = false; error = 'ADB_TRANSPORT_UNAVAILABLE' }
      }
    }
    return {
      enabled: this.config.enabled === true, serial: this.config.serial ?? null,
      executor: this.config.executor ?? 'adb', auto_connect: this.config.adbAutoConnect === true,
      transport_ready: ready, transport_uid: uid, error,
    }
  }

  /** Whether this descriptor can use the bridge when invoked by capability id. */
  canExecute(descriptor: AppfnDescriptorLike): boolean {
    return this.config.enabled === true
      && surfaceAllows(descriptor.capabilityId)
      && isBridgeableAppFunction(descriptor)
      && (descriptor.sideEffect === 'none' || this.sideEffectsAllowed())
  }

  sideEffectsAllowed(): boolean {
    return this.config.allowSideEffects === true || this.ctx.osAuthorization !== undefined
  }

  /** Whether this descriptor should also be exposed as a first-class model tool. */
  shouldProject(descriptor: AppfnDescriptorLike): boolean {
    return this.canExecute(descriptor)
      && !(this.config.excludeCapabilityIds ?? []).includes(descriptor.capabilityId)
  }

  /** su mode runs locally on the device, so no adb serial is required there. */
  private requireSerial(): string | JsonObject {
    if ((this.config.executor ?? 'adb') === 'su') return this.config.serial ?? 'ondevice'
    const serial = this.config.serial
    if (serial === undefined || serial.length === 0) {
      return brokerFailure('BRIDGE_SERIAL_REQUIRED', 'appfnAdbBridge.serial must name an adb device when the bridge is enabled', false, 'blocked')
    }
    return serial
  }

  async execute(descriptor: AppfnDescriptorLike, args: JsonObject, exec: ToolRunContext): Promise<JsonObject> {
    if (!surfaceAllows(descriptor.capabilityId)) return brokerFailure('APPFUNCTION_OUTSIDE_SURFACE',
      'This AppFunction is outside the configured interface set. Use the App GUI.', false, 'denied')
    const permissionError = this.ctx.osAuthorization?.checkExecution(exec) ?? this.ctx.get('osIntentReview')?.checkExecution(exec)
    if (permissionError) return brokerFailure(permissionError, 'The current call has no valid runtime authorization', false, 'denied')
    if (!this.ctx.osSessions.owns(exec.agent)) {
      return brokerFailure('NO_ANDROID_SESSION', 'OS tools require a live Android-owned DeepSeekHarness Session', false)
    }
    if (this.config.enabled !== true) {
      return brokerFailure('BRIDGE_DISABLED', 'the AppFunctions ADB shell bridge is disabled', false, 'blocked')
    }
    const serial = this.requireSerial()
    if (typeof serial !== 'string') return serial
    if (descriptor.sideEffect !== 'none' && !this.sideEffectsAllowed()) {
      return {
        status: 'blocked',
        backend: ADB_SHELL_BRIDGE,
        error: {
          code: 'BRIDGE_CONFIRMATION_REQUIRED',
          message: 'side-effecting AppFunction requires confirmation; bridge confirmation gate is not implemented',
          retryable: false,
        },
      }
    }
    const parsed = splitAppfnCapabilityId(descriptor.capabilityId)
    const packageName = descriptor.providerPackage ?? parsed?.packageName
    const functionId = parsed?.functionId
    if (packageName === undefined || functionId === undefined
      || !SAFE_REMOTE_TOKEN.test(packageName) || !SAFE_REMOTE_TOKEN.test(functionId)) {
      return brokerFailure('BRIDGE_INVALID_TARGET', `AppFunction capability id ${descriptor.capabilityId} is not a safe bridge target`, false)
    }
    // Saved personal values: {{profile:field}} placeholders are filled in here,
    // after the model's call, and masked again in the App's result.
    const fields = profileFieldsIn(args)
    let profile: Record<string, string> | undefined
    if (fields.length > 0) {
      const resolved = await resolveProfileValues(this.ctx, exec, fields)
      if ('error' in resolved) return { ...resolved.error, backend: ADB_SHELL_BRIDGE }
      profile = resolved.values
      args = substituteProfile(args, profile) as JsonObject
    }
    const finish = (result: JsonObject): JsonObject => profile ? maskProfileValues(result, profile) as JsonObject : result
    // adb shell re-joins surplus argv entries with spaces, so the whole remote
    // command travels as one pre-quoted string argument.
    if (EXTRA_ACTION_TARGETS.has(`${packageName}/${functionId}`)) {
      const sessionId = String(exec.agent.id)
      const actionId = bridgeActionId(sessionId, String(exec.callId), descriptor.capabilityId)
      const remote = buildExtrasExecuteCommand(packageName, functionId, args, sessionId, actionId)
      const result = await this.run(serial, remote, exec.signal, packageName, functionId, 'adb_shell_app_process', exec)
      return finish({ ...result, action_id: actionId })
    }
    const remote = buildExecuteCommand(packageName, functionId, args)
    return finish(await this.run(serial, remote, exec.signal, packageName, functionId, 'adb_shell', exec))
  }

  /**
   * Executes one compiled OS facade alias through Android's real
   * AppFunctionManagerService. This deliberately does not consult the global
   * side-effect bridge escape hatch: the model has already selected a declared
   * reversible OS child tool, while the package/function target remains fixed
   * here and the provider enforces a durable operation id.
   */
  async executeSystemFacade(
    target: SystemFacadeAppFunctionTarget,
    args: JsonObject,
    exec: ToolRunContext,
  ): Promise<JsonObject> {
    const permissionError = this.ctx.osAuthorization?.checkExecution(exec) ?? this.ctx.get('osIntentReview')?.checkExecution(exec)
    if (permissionError) return brokerFailure(permissionError, 'The current call has no valid runtime authorization', false, 'denied')
    if (!this.ctx.osSessions.owns(exec.agent)) {
      return brokerFailure('NO_ANDROID_SESSION', 'OS tools require a live Android-owned DeepSeekHarness Session', false)
    }
    if (this.config.enabled !== true) {
      return brokerFailure('BRIDGE_DISABLED', 'the AppFunctions ADB shell bridge is disabled', false, 'blocked')
    }
    const serial = this.requireSerial()
    if (typeof serial !== 'string') return serial
    const key = `${target.packageName}/${target.functionId}`
    if (!SYSTEM_FACADE_TARGETS.has(key)
      || !SAFE_REMOTE_TOKEN.test(target.packageName) || !SAFE_REMOTE_TOKEN.test(target.functionId)) {
      return brokerFailure('BRIDGE_INVALID_SYSTEM_FACADE_TARGET', 'the requested AppFunction is not a compiled OS facade target', false)
    }
    const remote = buildExecuteCommand(target.packageName, target.functionId, args)
    return await this.run(serial, remote, exec.signal, target.packageName, target.functionId, 'adb_shell', exec)
  }

  private async run(
    serial: string,
    remote: string,
    signal: AbortSignal,
    packageName: string,
    functionId: string,
    transport = 'adb_shell',
    execution?: ToolRunContext,
  ): Promise<JsonObject> {
    if (signal.aborted) return brokerFailure('CALL_CANCELLED', 'Call cancelled before execution', false, 'cancelled')
    const executor = this.config.executor ?? 'adb'
    const startedAt = Date.now()
    const effectiveTransport = executor === 'su' ? transport.replace(/^adb_/u, 'su_') : transport
    let observedUid: string | null = null
    let callerVerified = false
    let probeError: JsonObject | undefined
    const withBridge = (result: JsonObject): JsonObject => ({
      ...(executor === 'adb' ? { backend: ADB_SHELL_BRIDGE } : {}),
      ...result,
      bridge: {
        transport: effectiveTransport,
        android_serial: serial,
        system_broker: 'AppFunctionManagerService',
        caller_identity: executor === 'su' ? 'root' : callerVerified ? 'com.android.shell' : null,
        ...(executor === 'adb' ? { transport_uid: observedUid } : {}),
        ...(probeError ? { probe_error: probeError } : {}),
        provider_package: packageName,
        function_id: functionId,
        duration_ms: Math.max(0, Date.now() - startedAt),
      },
    })
    try { await this.ensureConnection() }
    catch {
      const failure = brokerFailure('ADB_TRANSPORT_UNAVAILABLE', 'Device-local ADB could not reconnect', executor === 'su', executor === 'su' ? 'denied' : 'blocked')
      return executor === 'su' ? failure : withBridge(failure)
    }
    if (signal.aborted) {
      const failure = brokerFailure('CALL_CANCELLED', 'Call cancelled before execution', false, 'cancelled')
      return executor === 'su' ? failure : withBridge(failure)
    }
    if (executor === 'adb') {
      if (this.ctx.osAuthorization) {
        const error = execution ? this.ctx.osAuthorization.checkExecution(execution) ?? this.ctx.get('osIntentReview')?.checkExecution(execution) : 'AUTHORIZATION_REQUIRED'
        if (error) return withBridge(brokerFailure(error, 'Runtime authorization changed before AppFunction dispatch', false, 'denied'))
      }
      const identity = await this.probeShellIdentity(serial, signal)
      observedUid = identity.uid
      probeError = identity.probeError
      if (signal.aborted) return withBridge(brokerFailure('CALL_CANCELLED', 'Call cancelled during identity verification', false, 'cancelled'))
      if (!identity.ready) {
        const message = identity.error === 'ADB_SHELL_IDENTITY_REQUIRED'
          ? 'AppFunction transport requires ADB shell UID 2000'
          : 'ADB caller identity could not be verified'
        return withBridge(brokerFailure(identity.error!, message, false, 'blocked'))
      }
    }
    if (signal.aborted) {
      const failure = brokerFailure('CALL_CANCELLED', 'Call cancelled before execution', false, 'cancelled')
      return executor === 'su' ? failure : withBridge(failure)
    }
    if (this.ctx.osAuthorization) {
      const error = execution ? this.ctx.osAuthorization.checkExecution(execution) ?? this.ctx.get('osIntentReview')?.checkExecution(execution) : 'AUTHORIZATION_REQUIRED'
      if (error) {
        const failure = brokerFailure(error, 'Runtime authorization changed before AppFunction dispatch', false, 'denied')
        return executor === 'su' ? failure : withBridge(failure)
      }
    }
    // Reconnect before execution; never replay a potentially side-effecting call.
    const timeoutMs = this.config.timeoutMs ?? 45_000
    // adb: the remote command travels as one pre-quoted string argument because
    // adb shell re-joins surplus argv entries with spaces. su: `-c` takes the
    // same single string and the local shell re-parses it.
    const command: [file: string, args: string[]] = executor === 'su'
      ? [this.config.suPath ?? '/system/xbin/su', ['-c', remote]]
      : [this.config.adbPath ?? 'adb', ['-s', serial, 'shell', guardShellCommand(remote)]]
    return new Promise<JsonObject>((resolve) => {
      const finish = (result: JsonObject): void => resolve(withBridge(result))
      callerVerified = executor === 'adb'
      execFile(command[0], command[1], { timeout: timeoutMs, maxBuffer: 4 * 1024 * 1024 }, (error, stdout, stderr) => {
        if (signal.aborted) {
          finish(brokerFailure('CALL_CANCELLED', 'ADB bridge call was cancelled', true, 'cancelled'))
          return
        }
        if (error !== null) {
          if (error.killed === true) {
            finish({
              status: 'timeout',
              backend: ADB_SHELL_BRIDGE,
              error: {
                code: 'ADB_BRIDGE_TIMEOUT',
                message: `${executor === 'su' ? 'su' : 'adb shell'} did not finish within ${timeoutMs}ms`,
                retryable: false,
              },
            })
            return
          }
          const result = mapExecutionError(error, String(stderr ?? ''), String(stdout ?? ''))
          if (isObject(result.error) && result.error.code === 'ADB_SHELL_IDENTITY_REQUIRED') {
            callerVerified = false
            observedUid = null
          }
          finish(result)
          return
        }
        finish(mapSuccess(String(stdout)))
      })
    })
  }
}

function mapSuccess(stdout: string): JsonObject {
  const trimmed = stdout.trim()
  if (trimmed.length === 0) return { status: 'success', data: {}, backend: ADB_SHELL_BRIDGE }
  let parsed: unknown
  try {
    parsed = JSON.parse(trimmed)
  } catch {
    return brokerFailure('BRIDGE_MALFORMED_OUTPUT', `adb shell returned non-JSON output: ${trimmed.slice(0, 200)}`, false, 'failed')
  }
  const data: JsonObject = isObject(parsed) ? parsed : { value: parsed as JsonValue }
  return { status: 'success', data, backend: ADB_SHELL_BRIDGE }
}

function mapExecutionError(error: Error, stderr: string, stdout: string): JsonObject {
  if ((error as Error & { code?: number | string }).code === 125 && stderr.split(/\r?\n/u).some(line => line.trim() === SHELL_IDENTITY_MARKER)) {
    return { ...brokerFailure('ADB_SHELL_IDENTITY_REQUIRED', 'AppFunction transport requires ADB shell UID 2000', false, 'blocked'), backend: ADB_SHELL_BRIDGE }
  }
  const detail = (stderr.trim() || stdout.trim() || error.message).slice(0, 500)
  const match = /\(code (\d+)\)/u.exec(detail)
  if (match !== null) {
    const numeric = Number(match[1])
    const code = APPFN_ERROR_CODES[numeric] ?? 'APP_FUNCTION_EXECUTION_FAILED'
    return { ...brokerFailure(code, detail, false, 'failed'), backend: ADB_SHELL_BRIDGE }
  }
  return { ...brokerFailure('ADB_COMMAND_FAILED', detail, false, 'failed'), backend: ADB_SHELL_BRIDGE }
}

function isObject(value: unknown): value is JsonObject {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}
