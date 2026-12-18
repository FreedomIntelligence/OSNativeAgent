import { afterEach, describe, expect, it, vi } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import type { ToolRunContext } from '@deepseek-ai/dsh-tools'
import { appfunctionSurface, surfaceAllows, surfaceMetadata, searchSurfaceCatalog } from './appfunction-surface.js'
import { PAPER_APPFUNCTIONS } from './paper-appfunctions.js'
import { AndroidToolInvoker } from './invoker.js'
import type { CapabilityDescriptor } from './capabilities.js'

const original = 'com.dynamicworld.ticketbooking/bookTicket'
const added = 'com.dynamicworld.ticketbooking/listTravelerProfiles'

describe('paper AppFunction membership', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('keeps OS and GUI tools, allows the 118 pinned ids, and rejects new and guessed AppFunctions', () => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', 'paper-main')
    expect(new Set(PAPER_APPFUNCTIONS.capability_ids).size).toBe(118)
    for (const id of PAPER_APPFUNCTIONS.capability_ids) expect(surfaceAllows(id)).toBe(true)
    expect(surfaceAllows('gui.screenshot')).toBe(true)
    expect(surfaceAllows('os.device_tools.call_device_tool.v1')).toBe(true)
    expect(surfaceAllows(added)).toBe(false)
    expect(surfaceAllows('com.unlisted.app/guessed')).toBe(false)
    expect(surfaceMetadata()).toMatchObject({ mode: 'paper-main', declared_function_count: 118,
      source_commit: '78de2d984dce2eabe1dfcee94dda0ab875370c06' })
  })

  it('defaults to the current full surface and fails closed on a misspelled setting', () => {
    expect(appfunctionSurface({})).toBe('all')
    expect(surfaceAllows(added, 'all')).toBe(true)
    expect(() => appfunctionSurface({ OSA_APPFUNCTION_SURFACE: 'paper-mian' })).toThrow('OSA_APPFUNCTION_SURFACE')
  })

  it('adds only traveler profiles with a distinct experiment identity', () => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', 'paper-main-plus-travelers')
    expect(appfunctionSurface()).toBe('paper-main-plus-travelers')
    for (const id of PAPER_APPFUNCTIONS.capability_ids) expect(surfaceAllows(id)).toBe(true)
    expect(surfaceAllows(added)).toBe(true)
    expect(surfaceAllows('com.dynamicworld.hotelbooking/listHotelRooms')).toBe(false)
    expect(surfaceAllows('com.dynamicworld.shopping/osnative.shopping.product.get.v1')).toBe(false)
    expect(surfaceAllows('com.unlisted.app/guessed')).toBe(false)
    expect(surfaceMetadata()).toMatchObject({
      mode: 'paper-main-plus-travelers', id: 'paper-main-78de2d9-plus-travelers',
      base_manifest_sha256: PAPER_APPFUNCTIONS.manifest_sha256,
      base_declared_function_count: 118, declared_function_count: 119,
      added_capability_ids: [added],
    })
  })

  it('none removes every AppFunction, keeps OS and GUI tools, and searches no App functions', () => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', 'none')
    expect(appfunctionSurface()).toBe('none')
    for (const id of [original, added, ...PAPER_APPFUNCTIONS.capability_ids]) expect(surfaceAllows(id)).toBe(false)
    expect(surfaceAllows('gui.screenshot')).toBe(true)
    expect(surfaceAllows('os.device_tools.call_device_tool.v1')).toBe(true)
    expect(surfaceAllows('os.monitor.register')).toBe(true)
    expect(surfaceMetadata()).toEqual({ mode: 'none', declared_function_count: 0 })
    const result = searchSurfaceCatalog([{
      capabilityId: original, toolName: 'book', displayName: 'book', description: 'ticket booking',
      modelInputSchema: { type: 'object', properties: {} }, providerOutputSchema: {},
      backend: 'ANDROID_APPFUNCTIONS', availability: 'available', sideEffect: 'reversible',
      sensitivity: 'NONE', requiresUserPresence: false, providerPackage: 'com.dynamicworld.ticketbooking', raw: {},
    }], { query: 'ticket' }, () => true)
    expect(result).toMatchObject({ data: { catalog_size: 0, matches: [] } })
  })

  it('filters search before applying the requested limit and never returns excluded metadata', () => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', 'paper-main')
    const descriptor = (capabilityId: string, name: string): CapabilityDescriptor => ({
      capabilityId, toolName: name, displayName: name, description: 'ticket traveler booking',
      modelInputSchema: { type: 'object', properties: {} }, providerOutputSchema: {},
      backend: 'ANDROID_APPFUNCTIONS', availability: 'blocked_build', sideEffect: 'reversible',
      sensitivity: 'NONE', requiresUserPresence: false, providerPackage: 'com.dynamicworld.ticketbooking', raw: {},
    })
    const result = searchSurfaceCatalog([descriptor(added, 'excluded'), descriptor(original, 'allowed')],
      { query: 'ticket', limit: 1 }, () => true)
    expect(JSON.stringify(result)).not.toContain(added)
    expect(result).toMatchObject({ data: { catalog_size: 1, matches: [{ capability_id: original,
      backend: 'ADB_SHELL_BRIDGE', availability: 'available' }] } })
  })

  it.each([
    ['paper-main', added],
    ['paper-main-plus-travelers', 'com.dynamicworld.hotelbooking/listHotelRooms'],
    ['none', original],
  ])('rejects excluded generic execution before Android dispatch in %s', async (surface, excluded) => {
    vi.stubEnv('OSA_APPFUNCTION_SURFACE', surface)
    const ctx = new Context()
    const request = vi.fn()
    ctx.provide('osSessions', { owns: () => true })
    ctx.provide('osAndroid', { request })
    const invoker = new AndroidToolInvoker(ctx, {})
    const result = await invoker.invoke(excluded, {}, {
      agent: { id: 'session-1' }, callId: 'call-1', signal: new AbortController().signal,
    } as unknown as ToolRunContext)
    expect(result).toMatchObject({ status: 'denied', error: { code: 'APPFUNCTION_OUTSIDE_SURFACE' } })
    expect(request).not.toHaveBeenCalled()
  })
})
