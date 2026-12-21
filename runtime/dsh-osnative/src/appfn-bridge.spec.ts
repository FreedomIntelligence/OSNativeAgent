import { execFile, execFileSync } from 'node:child_process'
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, delimiter } from 'node:path'
import { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  ADB_SHELL_BRIDGE,
  AppfnBridgeService,
  buildExecuteCommand,
  buildExtrasExecuteCommand,
  bridgeActionId,
  guardShellCommand,
  isBridgeableAppFunction,
  shellQuote,
  splitAppfnCapabilityId,
  type AppfnDescriptorLike,
} from './appfn-bridge.js'
import type { JsonObject } from './wire.js'

vi.mock('node:child_process', async (importOriginal) => ({
  ...await importOriginal<typeof import('node:child_process')>(), execFile: vi.fn(),
}))

type ExecFileCallback = (error: (Error & { killed?: boolean }) | null, stdout: string, stderr: string) => void

const execFileMock = vi.mocked(execFile)

describe('device-local ADB recovery', () => {
  beforeEach(() => { execFileMock.mockReset() })

  it('does not replay a write after a transport error', async () => {
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      if (args.includes('get-state')) callback(null, 'device', '')
      else if (args[3] === 'id') callback(null, '2000', '')
      else callback(new Error('connection lost after dispatch'), '', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: '127.0.0.1:5555', adbAutoConnect: true, allowSideEffects: true })
    expect((await bridge.execute(WRITE_DESCRIPTOR, { title: 'one write' }, fakeExec())).status).toBe('failed')
    expect(businessCalls()).toHaveLength(1)
  })
  it('shares reconnection and verifies the device after connect', async () => {
    let connected = false
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      if (args[0] === 'connect') { connected = true; callback(null, 'connected', '') }
      else if (connected && args.includes('id')) callback(null, '2000', '')
      else callback(connected ? null : new Error('not found'), connected ? 'device' : '', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: '127.0.0.1:5555', adbAutoConnect: true })
    const statuses = await Promise.all([bridge.status(), bridge.status()])
    expect(statuses.every(status => status.transport_ready === true)).toBe(true)
    expect(execFileMock.mock.calls.filter(call => (call[1] as string[])[0] === 'connect')).toHaveLength(1)
  })

  it('does not mistake connect exit zero for an online device', async () => {
    mockAdb('failed to connect')
    const bridge = createBridge({ enabled: true, serial: '127.0.0.1:5555', adbAutoConnect: true })
    expect((await bridge.status()).transport_ready).toBe(false)
  })

  it('refuses readiness when online adbd runs as root instead of shell', async () => {
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(null, args.includes('get-state') ? 'device' : '0', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: '127.0.0.1:5555', adbAutoConnect: true })
    expect(await bridge.status()).toMatchObject({
      transport_ready: false, transport_uid: '0', error: 'ADB_SHELL_IDENTITY_REQUIRED',
    })
  })

  it('rejects automatic connections to another host', () => {
    expect(() => createBridge({ serial: '10.0.2.2:5555', adbAutoConnect: true })).toThrow('device-local')
  })

  it.each([
    ['2000', true, null],
    ['0', false, 'ADB_SHELL_IDENTITY_REQUIRED'],
  ])('checks host ADB identity %s without enabling automatic reconnection', async (uid, ready, error) => {
    mockAdb(uid as string)
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', adbAutoConnect: false })
    expect(await bridge.status()).toMatchObject({
      auto_connect: false, transport_ready: ready, transport_uid: uid, error,
    })
    expect(execFileMock.mock.calls).toHaveLength(1)
    expect(execFileMock.mock.calls[0][1]).toEqual(['-s', 'emulator-5554', 'shell', 'id', '-u'])
  })

  it('reports an unavailable host transport without attempting to connect', async () => {
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(new Error('offline'), '', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', adbAutoConnect: false })
    expect(await bridge.status()).toMatchObject({
      transport_ready: false, transport_uid: null, error: 'ADB_TRANSPORT_UNAVAILABLE',
    })
    expect(execFileMock.mock.calls).toHaveLength(3)
    expect(execFileMock.mock.calls.every(call => (call[1] as string[]).join(' ') === '-s emulator-5554 shell id -u')).toBe(true)
  })

  it('refuses readiness without a selected ADB serial', async () => {
    const bridge = createBridge({ enabled: true })
    expect(await bridge.status()).toMatchObject({
      transport_ready: false, transport_uid: null, error: 'BRIDGE_SERIAL_REQUIRED',
    })
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('does not probe an inactive bridge', async () => {
    const bridge = createBridge({ enabled: false, serial: 'emulator-5554' })
    expect((await bridge.status()).transport_ready).toBeNull()
    expect(execFileMock).not.toHaveBeenCalled()
  })
})

function mockAdb(stdout: string, stderr = '', error: (Error & { killed?: boolean }) | null = null): void {
  execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
    if (args[3] === 'id') callback(null, stdout === '0' || stdout === '2000' ? stdout : '2000', '')
    else callback(error, stdout, stderr)
  }) as typeof execFile)
}

const READ_DESCRIPTOR: AppfnDescriptorLike = {
  capabilityId: 'com.dynamicworld.calendar/osnative.calendar.get_calendars.v1',
  backend: 'ANDROID_APPFUNCTIONS',
  availability: 'blocked_build',
  sideEffect: 'none',
  providerPackage: 'com.dynamicworld.calendar',
}

const WRITE_DESCRIPTOR: AppfnDescriptorLike = {
  ...READ_DESCRIPTOR,
  capabilityId: 'com.dynamicworld.calendar/osnative.calendar.create_event.v1',
  sideEffect: 'reversible',
}

function fakeExec(): ToolRunContext {
  return {
    agent: { id: 'session-1' },
    callId: 'call-1',
    signal: new AbortController().signal,
  } as unknown as ToolRunContext
}

function createBridge(config: ConstructorParameters<typeof AppfnBridgeService>[1], owns = true): AppfnBridgeService {
  const ctx = new Context()
  ctx.provide('osSessions', { owns: () => owns })
  return new AppfnBridgeService(ctx, config)
}

describe('appfn bridge helpers', () => {
  it('keeps action identity stable for retries but distinct across calls and sessions', () => {
    const action = bridgeActionId('session-1', 'call-1', 'target')
    expect(action).toMatch(/^action-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/u)
    expect(bridgeActionId('session-1', 'call-1', 'target')).toBe(action)
    expect(bridgeActionId('session-1', 'call-2', 'target')).not.toBe(action)
    expect(bridgeActionId('session-2', 'call-1', 'target')).not.toBe(action)
    expect(bridgeActionId('session-1', 'call-1', 'another')).not.toBe(action)
  })

  it('transports action identity outside unchanged business parameters', () => {
    const args = { sku: "it's", quantity: 2 }
    const command = buildExtrasExecuteCommand('com.dynamicworld.shopping', 'osnative.shopping.cart.add.v1', args, 'session-1', 'action-12345678-1234-1234-1234-123456789abc')
    expect(command).toContain('app_process /system/bin org.osnative.agent.appfunctions.ShellAppFunctionBridge')
    expect(command).toContain('"parameters":{"sku":')
    expect(command).toContain('"session_id":"session-1","action_id":')
    expect(args).toEqual({ sku: "it's", quantity: 2 })
  })
  it('identifies bridgeable AppFunction descriptors', () => {
    expect(isBridgeableAppFunction(READ_DESCRIPTOR)).toBe(true)
    expect(isBridgeableAppFunction({ ...READ_DESCRIPTOR, backend: 'ANDROID_SYSTEM' })).toBe(false)
    expect(isBridgeableAppFunction({ ...READ_DESCRIPTOR, availability: 'available' })).toBe(false)
  })

  it('keeps explicitly excluded compatibility schemas out of model projection', () => {
    const bridge = createBridge({
      enabled: true,
      serial: 'emulator-5554',
      excludeCapabilityIds: [READ_DESCRIPTOR.capabilityId],
    })
    expect(bridge.shouldProject(READ_DESCRIPTOR)).toBe(false)
    expect(bridge.canExecute(READ_DESCRIPTOR)).toBe(true)
  })

  it('projects only executable side-effect classes for the current bridge config', () => {
    const readBridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    expect(readBridge.shouldProject(READ_DESCRIPTOR)).toBe(true)
    expect(readBridge.shouldProject(WRITE_DESCRIPTOR)).toBe(false)
    const benchmarkBridge = createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true })
    expect(benchmarkBridge.shouldProject(WRITE_DESCRIPTOR)).toBe(true)
  })

  it('splits capability ids into package and function id', () => {
    expect(splitAppfnCapabilityId('com.example.app/osnative.calendar.get_calendars.v1')).toEqual({
      packageName: 'com.example.app',
      functionId: 'osnative.calendar.get_calendars.v1',
    })
    expect(splitAppfnCapabilityId('nopackage')).toBeUndefined()
    expect(splitAppfnCapabilityId('com.example/')).toBeUndefined()
  })

  it('shell-quotes JSON parameters for the single-string remote command', () => {
    expect(shellQuote('{"a":1}')).toBe(`'{"a":1}'`)
    expect(shellQuote(`{"a":"it's"}`)).toBe(`'{"a":"it'"'"'s"}'`)
    expect(buildExecuteCommand('com.pkg', 'osnative.fn.v1', { a: `it's` })).toBe(
      `cmd app_function execute-app-function --package com.pkg --function osnative.fn.v1 --parameters '{"a":"it'"'"'s"}'`,
    )
  })
})

describe('AppfnBridgeService.execute', () => {
  beforeEach(() => {
    execFileMock.mockReset()
  })

  it.each([
    ['com.dynamicworld.shopping', 'osnative.shopping.cart.add.v1'],
    ['com.dynamicworld.shopping', 'osnative.shopping.cart.set_quantity.v1'],
    ['com.dynamicworld.shopping', 'osnative.shopping.coupon.claim.v1'],
    ['com.dynamicworld.shopping', 'osnative.shopping.checkout.select_coupons.v1'],
    ['com.dynamicworld.sms', 'osnative.messages.send.v1'],
    ['org.osnative.notes', 'osnative.notes.create.v1'],
    ['org.osnative.notes', 'osnative.notes.append.v1'],
    ['org.osnative.alarm', 'osnative.alarm.create.v1'],
    ['org.osnative.alarm', 'osnative.alarm.modify.v1'],
    ['org.osnative.alarm', 'osnative.alarm.delete.v1'],
    ['org.osnative.collections', 'osnative.collections.add.v1'],
    ['org.osnative.collections', 'osnative.collections.delete.v1'],
  ])('sends extras for %s/%s without changing model arguments', async (providerPackage, functionId) => {
    mockAdb('{"duplicate":[false]}')
    const descriptor = { ...WRITE_DESCRIPTOR, providerPackage, capabilityId: `${providerPackage}/${functionId}` }
    const bridge = createBridge({ enabled: true, serial: 'emulator-5558', allowSideEffects: true })
    const args = { sample: 'value' }
    const result = await bridge.execute(descriptor, args, fakeExec())
    const argv = businessCalls()[0][1] as string[]
    expect(argv[3]).toContain('ShellAppFunctionBridge')
    expect(result).toMatchObject({ status: 'success', bridge: { transport: 'adb_shell_app_process', caller_identity: 'com.android.shell' } })
    expect(result.action_id).toBe(bridgeActionId('session-1', 'call-1', descriptor.capabilityId))
    expect(args).toEqual({ sample: 'value' })
  })

  it('builds one adb shell argument and parses JSON stdout', async () => {
    mockAdb('{"calendars":[{"name":"local"}]}')
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    const result = await bridge.execute(READ_DESCRIPTOR, { owner: "o'brien" }, fakeExec())
    expect(execFileMock).toHaveBeenCalledTimes(2)
    const [file, argv] = businessCalls()[0] as unknown as [string, string[]]
    expect(file).toBe('adb')
    expect(argv[0]).toBe('-s')
    expect(argv[1]).toBe('emulator-5554')
    expect(argv[2]).toBe('shell')
    expect(argv).toHaveLength(4)
    expect(argv[3]).toBe(guardShellCommand(
      `cmd app_function execute-app-function --package com.dynamicworld.calendar --function osnative.calendar.get_calendars.v1 --parameters '{"owner":"o'"'"'brien"}'`,
    ))
    expect(result).toMatchObject({
      status: 'success',
      data: { calendars: [{ name: 'local' }] },
      backend: ADB_SHELL_BRIDGE,
      bridge: {
        transport: 'adb_shell',
        system_broker: 'AppFunctionManagerService',
        caller_identity: 'com.android.shell',
        provider_package: 'com.dynamicworld.calendar',
        function_id: 'osnative.calendar.get_calendars.v1',
      },
    })
    expect((result.bridge as JsonObject).duration_ms).toEqual(expect.any(Number))
  })

  it('maps AppFunctionException code 1003 to APP_FUNCTION_NOT_FOUND', async () => {
    mockAdb('', 'Error executing app function: android.app.appfunctions.AppFunctionException: App function not found. (code 1003)', Object.assign(new Error('exit 1'), { killed: false }))
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect(result.status).toBe('failed')
    expect(result.backend).toBe(ADB_SHELL_BRIDGE)
    const error = result.error as JsonObject
    expect(error.code).toBe('APP_FUNCTION_NOT_FOUND')
    expect(error.retryable).toBe(false)
  })

  it('maps unknown AppFunctionException codes to APP_FUNCTION_EXECUTION_FAILED', async () => {
    mockAdb('', 'Error executing app function: android.app.appfunctions.AppFunctionException: denied. (code 1001)', Object.assign(new Error('exit 1'), { killed: false }))
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect(result.status).toBe('failed')
    expect((result.error as JsonObject).code).toBe('APP_FUNCTION_EXECUTION_FAILED')
  })

  it('maps a killed adb process to timeout', async () => {
    mockAdb('', '', Object.assign(new Error('timed out'), { killed: true }))
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', timeoutMs: 1_000 })
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect(result.status).toBe('timeout')
    expect((result.error as JsonObject).code).toBe('ADB_BRIDGE_TIMEOUT')
  })

  it('fails closed on side-effecting functions without allowSideEffects', async () => {
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    const result = await bridge.execute(WRITE_DESCRIPTOR, { title: 'x' }, fakeExec())
    expect(result).toEqual({
      status: 'blocked',
      backend: ADB_SHELL_BRIDGE,
      error: {
        code: 'BRIDGE_CONFIRMATION_REQUIRED',
        message: 'side-effecting AppFunction requires confirmation; bridge confirmation gate is not implemented',
        retryable: false,
      },
    })
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('allows side-effecting functions only with the explicit escape hatch', async () => {
    mockAdb('{"status":"ok"}')
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true })
    const result = await bridge.execute(WRITE_DESCRIPTOR, { title: 'x' }, fakeExec())
    expect(result.status).toBe('success')
    expect(businessCalls()).toHaveLength(1)
    expect(execFileMock).toHaveBeenCalledTimes(2)
  })

  it('rejects unsafe package or function tokens before spawning adb', async () => {
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true })
    const result = await bridge.execute(
      { ...WRITE_DESCRIPTOR, providerPackage: 'com.pkg; rm -rf /' },
      {},
      fakeExec(),
    )
    expect((result.error as JsonObject).code).toBe('BRIDGE_INVALID_TARGET')
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('requires the bridge to be enabled', async () => {
    const bridge = createBridge({ enabled: false, serial: 'emulator-5554' })
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect(result.status).toBe('blocked')
    expect((result.error as JsonObject).code).toBe('BRIDGE_DISABLED')
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('requires an adb serial when enabled', async () => {
    const bridge = createBridge({ enabled: true })
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect(result.status).toBe('blocked')
    expect((result.error as JsonObject).code).toBe('BRIDGE_SERIAL_REQUIRED')
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('runs the same remote command through su without an adb serial', async () => {
    mockAdb('{"calendars":[{"name":"local"}]}')
    const bridge = createBridge({ enabled: true, executor: 'su', suPath: '/system/xbin/su' })
    const result = await bridge.execute(READ_DESCRIPTOR, { owner: "o'brien" }, fakeExec())
    expect(execFileMock).toHaveBeenCalledOnce()
    const [file, argv] = execFileMock.mock.calls[0] as unknown as [string, string[]]
    expect(file).toBe('/system/xbin/su')
    expect(argv[0]).toBe('-c')
    expect(argv).toHaveLength(2)
    expect(argv[1]).toBe(
      `cmd app_function execute-app-function --package com.dynamicworld.calendar --function osnative.calendar.get_calendars.v1 --parameters '{"owner":"o'"'"'brien"}'`,
    )
    expect(result).toMatchObject({
      status: 'success',
      backend: ADB_SHELL_BRIDGE,
      bridge: {
        transport: 'su_shell',
        android_serial: 'ondevice',
        caller_identity: 'root',
      },
    })
  })

  it('labels the su extras transport distinctly', async () => {
    mockAdb('{"duplicate":[false]}')
    const bridge = createBridge({
      enabled: true,
      executor: 'su',
      allowSideEffects: true,
      serial: 'ondevice',
    })
    const descriptor = {
      ...WRITE_DESCRIPTOR,
      providerPackage: 'org.osnative.notes',
      capabilityId: 'org.osnative.notes/osnative.notes.create.v1',
    }
    const result = await bridge.execute(descriptor, { sample: 'value' }, fakeExec())
    const argv = execFileMock.mock.calls[0][1] as string[]
    expect(argv[1]).toContain('ShellAppFunctionBridge')
    expect(result).toMatchObject({ status: 'success', bridge: { transport: 'su_shell_app_process', caller_identity: 'root' } })
  })

  it('keeps the Android session gate', async () => {
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' }, false)
    const result = await bridge.execute(READ_DESCRIPTOR, {}, fakeExec())
    expect((result.error as JsonObject).code).toBe('NO_ANDROID_SESSION')
    expect(execFileMock).not.toHaveBeenCalled()
  })

  it('executes only a compiled Calendar facade target without globally enabling writes', async () => {
    mockAdb('{"operation_id":["action-00000000-0000-0000-0000-000000000001"]}')
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: false })
    const result = await bridge.executeSystemFacade({
      packageName: 'com.dynamicworld.calendar',
      functionId: 'osnative.calendar.create_event.v1',
    }, {
      title: 'Review',
      start_time: 100,
      end_time: 200,
      operation_id: 'action-00000000-0000-0000-0000-000000000001',
    }, fakeExec())
    expect(result.status).toBe('success')
    const [, argv] = businessCalls()[0] as unknown as [string, string[]]
    expect(argv[3]).toContain('--function osnative.calendar.create_event.v1')
    expect(argv[3]).toContain('operation_id')
  })

  it('rejects arbitrary targets from the internal facade path', async () => {
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    const result = await bridge.executeSystemFacade({
      packageName: 'com.dynamicworld.shopping',
      functionId: 'osnative.shopping.cart.add.v1',
    }, {}, fakeExec())
    expect((result.error as JsonObject).code).toBe('BRIDGE_INVALID_SYSTEM_FACADE_TARGET')
    expect(execFileMock).not.toHaveBeenCalled()
  })
})


function businessCalls(): typeof execFileMock.mock.calls {
  return execFileMock.mock.calls.filter(call => {
    const args = call[1] as string[]
    return args[2] === 'shell' && args[3] !== 'id'
  })
}

type DispatchPath = 'read' | 'extras' | 'facade'

function dispatch(bridge: AppfnBridgeService, path: DispatchPath, exec = fakeExec()): Promise<JsonObject> {
  if (path === 'facade') return bridge.executeSystemFacade({
    packageName: 'com.dynamicworld.calendar', functionId: 'osnative.calendar.create_event.v1',
  }, { title: "it's unchanged" }, exec)
  const descriptor = path === 'extras'
    ? { ...WRITE_DESCRIPTOR, providerPackage: 'org.osnative.notes', capabilityId: 'org.osnative.notes/osnative.notes.create.v1' }
    : READ_DESCRIPTOR
  return bridge.execute(descriptor, { title: "it's unchanged" }, exec)
}

describe('AppFunction dispatch caller identity', () => {
  beforeEach(() => { execFileMock.mockReset() })

  it.each(['read', 'extras', 'facade'] as DispatchPath[])('rechecks %s after an earlier ready status', async (path) => {
    let uid = '2000'
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(null, args[3] === 'id' ? uid : '{"items":[]}', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true })
    expect((await bridge.status()).transport_ready).toBe(true)
    uid = '0'
    const result = await dispatch(bridge, path)
    expect(result).toMatchObject({ status: 'blocked', error: { code: 'ADB_SHELL_IDENTITY_REQUIRED', retryable: false },
      bridge: { caller_identity: null, transport_uid: '0', android_serial: 'emulator-5554' } })
    expect(businessCalls()).toHaveLength(0)
    expect(execFileMock.mock.calls.every(call => (call[1] as string[]).join(' ') === '-s emulator-5554 shell id -u')).toBe(true)
  })

  it.each(['0', '10001', '', 'not-a-uid', 'PRIVATE_FIXTURE'])('does not dispatch with UID %j', async (uid) => {
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(null, uid, '')
    }) as typeof execFile)
    const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), 'extras')
    expect(result).toMatchObject({ status: 'blocked', error: { code: 'ADB_SHELL_IDENTITY_REQUIRED', retryable: false },
      bridge: { caller_identity: null } })
    expect(businessCalls()).toHaveLength(0)
    expect(JSON.stringify(result)).not.toContain('PRIVATE_FIXTURE')
    expect(execFileMock.mock.calls).toHaveLength(1)
  })

  it.each([false, true])('fails closed on a failed identity probe (timeout %s)', async (timeout) => {
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(Object.assign(new Error('PRIVATE_PROBE_DETAIL'), { killed: timeout }), 'PRIVATE_RESPONSE', 'PRIVATE_STDERR')
    }) as typeof execFile)
    const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), 'extras')
    expect(result).toMatchObject({ status: 'blocked', error: { code: 'ADB_TRANSPORT_UNAVAILABLE', retryable: false },
      bridge: { caller_identity: null, transport_uid: null } })
    expect(businessCalls()).toHaveLength(0)
    expect(JSON.stringify(result)).not.toContain('PRIVATE_')
    expect(execFileMock.mock.calls[0][2]).toMatchObject({ timeout: 10_000, maxBuffer: 16384 })
    expect(execFileMock.mock.calls).toHaveLength(3)
    expect(result).toMatchObject({ bridge: { probe_error: { attempts: 3, reason: timeout ? 'timeout' : 'probe_failed' } } })
  })

  it('recovers a transient identity timeout before dispatching the write exactly once', async () => {
    let probes = 0
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      if (args[3] === 'id' && ++probes === 1) callback(Object.assign(new Error('timeout'), { killed: true }), '', '')
      else callback(null, args[3] === 'id' ? '2000' : '{"items":[]}', '')
    }) as typeof execFile)
    expect(await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), 'extras')).toMatchObject({ status: 'success' })
    expect(probes).toBe(2)
    expect(businessCalls()).toHaveLength(1)
  })

  it('does not retry a missing adb executable or dispatch any business action', async () => {
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(Object.assign(new Error('PRIVATE_LOCAL_PATH'), { code: 'ENOENT' }), '', '')
    }) as typeof execFile)
    const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), 'extras')
    expect(result).toMatchObject({ status: 'blocked', bridge: { probe_error: { code: 'ENOENT', attempts: 1 } } })
    expect(execFileMock.mock.calls).toHaveLength(1)
    expect(businessCalls()).toHaveLength(0)
    expect(JSON.stringify(result)).not.toContain('PRIVATE_')
  })

  it.each(['read', 'extras', 'facade'] as DispatchPath[])('dispatches %s exactly once with a freshly verified shell', async (path) => {
    mockAdb('{"items":[]}')
    const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), path)
    expect(result).toMatchObject({ status: 'success', bridge: { caller_identity: 'com.android.shell', transport_uid: '2000' } })
    expect(businessCalls()).toHaveLength(1)
    expect(execFileMock.mock.calls).toHaveLength(2)
    expect(businessCalls()[0][1][3]).toContain('osnative_uid=$(id -u)')
    expect(businessCalls()[0][1][3]).toContain('unchanged')
  })

  it('does not cache an earlier failed identity', async () => {
    let uid = '0'
    execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
      callback(null, args[3] === 'id' ? uid : '{}', '')
    }) as typeof execFile)
    const bridge = createBridge({ enabled: true, serial: 'emulator-5554' })
    expect((await dispatch(bridge, 'read')).status).toBe('blocked')
    uid = '2000'
    expect((await dispatch(bridge, 'read')).status).toBe('success')
    expect(businessCalls()).toHaveLength(1)
  })

  it('rechecks cancellation after the identity probe', async () => {
    const controller = new AbortController()
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      controller.abort()
      callback(null, '2000', '')
    }) as typeof execFile)
    const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), 'extras',
      { ...fakeExec(), signal: controller.signal })
    expect(result).toMatchObject({ status: 'cancelled', error: { code: 'CALL_CANCELLED', retryable: false }, bridge: { caller_identity: null } })
    expect(businessCalls()).toHaveLength(0)
  })

  it('rechecks authorization after the identity probe', async () => {
    let revoked = false
    const ctx = new Context()
    ctx.provide('osSessions', { owns: () => true })
    ctx.provide('osAuthorization', { checkExecution: () => revoked ? 'AUTHORIZATION_EXPIRED' : undefined })
    execFileMock.mockImplementation(((_file: string, _args: string[], _options: unknown, callback: ExecFileCallback) => {
      revoked = true
      callback(null, '2000', '')
    }) as typeof execFile)
    const bridge = new AppfnBridgeService(ctx, { enabled: true, serial: 'emulator-5554', allowSideEffects: true })
    const result = await dispatch(bridge, 'extras')
    expect(result).toMatchObject({ status: 'denied', error: { code: 'AUTHORIZATION_EXPIRED', retryable: false }, bridge: { caller_identity: null } })
    expect(businessCalls()).toHaveLength(0)
  })

  it.each((['read', 'extras', 'facade'] as DispatchPath[]).flatMap(path =>
    ['0', '2000'].map(uid => [path, uid] as const),
  ))('checks the actual %s dispatch shell after probe UID2000 (actual UID %s)', async (path, actualUid) => {
    const directory = mkdtempSync(join(tmpdir(), 'osnative-shell-guard-'))
    const sentinel = join(directory, 'dispatched')
    writeFileSync(join(directory, 'id'), '#!/bin/sh\nprintf \'%s\\n\' "$TEST_ACTUAL_UID"\n', { mode: 0o700 })
    writeFileSync(join(directory, 'cmd'), '#!/bin/sh\nprintf \'called\\n\' >> "$TEST_SENTINEL"\nprintf \'%s\\n\' \'{"items":[]}\'\n', { mode: 0o700 })
    writeFileSync(join(directory, 'app_process'), '#!/bin/sh\nprintf \'called\\n\' >> "$TEST_SENTINEL"\nprintf \'%s\\n\' \'{"items":[]}\'\n', { mode: 0o700 })
    writeFileSync(join(directory, 'pm'), '#!/bin/sh\nprintf \'%s\\n\' \'package:/fixture/base.apk\'\n', { mode: 0o700 })
    try {
      execFileMock.mockImplementation(((_file: string, args: string[], _options: unknown, callback: ExecFileCallback) => {
        if (args[3] === 'id') { callback(null, '2000', ''); return }
        try {
          const output = execFileSync('/bin/sh', ['-c', args[3]!], {
            env: { ...process.env, PATH: directory + delimiter + process.env.PATH,
              TEST_ACTUAL_UID: actualUid, TEST_SENTINEL: sentinel }, stdio: ['ignore', 'pipe', 'pipe'], encoding: 'utf8',
          })
          callback(null, output, '')
        } catch (error: unknown) {
          const failure = error as { status: number; stdout: string; stderr: string }
          callback(Object.assign(new Error('remote command failed'), { code: failure.status }), String(failure.stdout), String(failure.stderr))
        }
      }) as typeof execFile)
      const result = await dispatch(createBridge({ enabled: true, serial: 'emulator-5554', allowSideEffects: true }), path)
      expect(existsSync(sentinel)).toBe(actualUid === '2000')
      expect(businessCalls()).toHaveLength(1)
      if (actualUid === '0') {
        expect(result).toMatchObject({ status: 'blocked', error: { code: 'ADB_SHELL_IDENTITY_REQUIRED', retryable: false },
          bridge: { caller_identity: null, transport_uid: null } })
      } else {
        expect(result).toMatchObject({ status: 'success', bridge: { caller_identity: 'com.android.shell' } })
      }
    } finally { rmSync(directory, { recursive: true, force: true }) }
  })
})
