import { PAPER_APPFUNCTIONS } from './paper-appfunctions.js'
import { nativeOperationAllowed } from './native-operations.js'
import { eventSourceCapabilityAllowed } from './event-sources.js'
import type { CapabilityDescriptor } from './capabilities.js'
import type { JsonObject } from './wire.js'

const paperIds = new Set<string>(PAPER_APPFUNCTIONS.capability_ids)
const travelerProfileId = 'com.dynamicworld.ticketbooking/listTravelerProfiles'
/** `none` is the ablation without App interfaces: App work goes through GUI; OS system tools stay. */
export type AppFunctionSurface = 'all' | 'paper-main' | 'paper-main-plus-travelers' | 'none'

export function appfunctionSurface(env: NodeJS.ProcessEnv = process.env): AppFunctionSurface {
  const value = env.OSA_APPFUNCTION_SURFACE ?? 'all'
  if (value !== 'all' && value !== 'paper-main' && value !== 'paper-main-plus-travelers' && value !== 'none') {
    throw new Error('OSA_APPFUNCTION_SURFACE must be all, paper-main, paper-main-plus-travelers or none')
  }
  return value
}

/** AppFunction ids have package/function form; ordinary OS/GUI ids do not. */
export function surfaceAllows(capabilityId: string, surface = appfunctionSurface()): boolean {
  // The native-operations ablation is checked first, so it also blocks App functions.
  if (!nativeOperationAllowed(capabilityId)) return false
  // Without pushed events, App follow/alert functions have nothing to drive.
  if (!eventSourceCapabilityAllowed(capabilityId)) return false
  if (!capabilityId.includes('/')) return true
  if (surface === 'none') return false
  return surface === 'all' || paperIds.has(capabilityId)
    || (surface === 'paper-main-plus-travelers' && capabilityId === travelerProfileId)
}

export function surfaceMetadata() {
  const surface = appfunctionSurface()
  if (surface === 'none') return { mode: surface, declared_function_count: 0 }
  if (surface === 'paper-main-plus-travelers') return {
    mode: surface, id: `${PAPER_APPFUNCTIONS.surface_id}-plus-travelers`,
    source_commit: PAPER_APPFUNCTIONS.source_commit,
    base_surface_id: PAPER_APPFUNCTIONS.surface_id,
    base_manifest_sha256: PAPER_APPFUNCTIONS.manifest_sha256,
    base_declared_function_count: PAPER_APPFUNCTIONS.function_count,
    added_capability_ids: [travelerProfileId],
    declared_function_count: PAPER_APPFUNCTIONS.function_count + 1,
  }
  return surface === 'all' ? { mode: 'all' } : {
    mode: 'paper-main', id: PAPER_APPFUNCTIONS.surface_id,
    source_commit: PAPER_APPFUNCTIONS.source_commit,
    manifest_sha256: PAPER_APPFUNCTIONS.manifest_sha256,
    declared_function_count: PAPER_APPFUNCTIONS.function_count,
  }
}

export const NO_APPFUNCTIONS_GUIDANCE = 'Interface configuration: App functions are unavailable. Operate Apps through the GUI tools; OS system tools, monitors and task tools remain available. Skill text that names App functions describes tools this configuration does not provide.'

/** Search the already-filtered live catalog before limiting results. */
export function searchSurfaceCatalog(catalog: readonly CapabilityDescriptor[], args: JsonObject,
  bridgeable: (descriptor: CapabilityDescriptor) => boolean): JsonObject {
  const query = typeof args.query === 'string' ? args.query.toLowerCase().trim() : ''
  const tokens = query.split(/[^a-z0-9_.]+/u).filter(token => token.length >= 2)
  const packageName = typeof args.package_name === 'string' && args.package_name ? args.package_name : undefined
  const sideEffect = typeof args.side_effect === 'string' ? args.side_effect : 'any'
  const limit = Math.max(1, Math.min(10, typeof args.limit === 'number' ? Math.trunc(args.limit) : 5))
  const matches = catalog.filter(descriptor => surfaceAllows(descriptor.capabilityId))
    .filter(descriptor => args.include_unavailable === true || descriptor.availability === 'available' || bridgeable(descriptor))
    .filter(descriptor => packageName === undefined || descriptor.providerPackage === packageName)
    .filter(descriptor => sideEffect === 'any' || descriptor.sideEffect === sideEffect)
    .map(descriptor => {
      const haystack = [descriptor.toolName, descriptor.capabilityId, descriptor.displayName,
        descriptor.description, descriptor.providerPackage ?? ''].join('\n').toLowerCase()
      return { descriptor, score: tokens.length ? tokens.filter(token => haystack.includes(token)).length : 1 }
    }).filter(item => item.score > 0).sort((a, b) => b.score - a.score).slice(0, limit)
    .map(({ descriptor: d }) => ({
      capability_id: d.capabilityId, tool_name: d.toolName, display_name: d.displayName,
      description: d.description.slice(0, 480), provider_package: d.providerPackage ?? '',
      input_schema: d.modelInputSchema as unknown as JsonObject, side_effect: d.sideEffect,
      requires_user_presence: d.requiresUserPresence,
      backend: bridgeable(d) ? 'ADB_SHELL_BRIDGE' : d.backend,
      availability: bridgeable(d) ? 'available' : d.availability,
      ...(bridgeable(d) ? { catalog_availability: d.availability,
        system_broker: 'AppFunctionManagerService', caller_identity: 'com.android.shell' } : {}),
    }))
  return { status: 'success', backend: 'RUNTIME_APPFUNCTION_SURFACE', data: {
    matches, catalog_size: catalog.filter(d => surfaceAllows(d.capabilityId)).length,
    appfunction_surface: surfaceMetadata(),
    applied_filters: { side_effect: sideEffect, package_name: packageName ?? null },
    ...(matches.length ? {} : { hint: 'No matching capability in this configured surface. Use system_apps_list and GUI for App functions outside this surface.' }),
  } }
}
