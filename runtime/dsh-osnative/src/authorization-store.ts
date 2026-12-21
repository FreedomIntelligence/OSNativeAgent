import { randomUUID } from 'node:crypto'
import { appendFileSync, existsSync, mkdirSync, readFileSync } from 'node:fs'
import { dirname } from 'node:path'
import { canonicalJson, isJsonValue, type JsonObject } from './wire.js'

export const PERMISSION_TIERS = ['observe', 'change', 'sensitive'] as const
export type PermissionTier = typeof PERMISSION_TIERS[number]
export interface PermissionGrant {
  readonly id: string
  readonly session_id: string
  readonly capability_id: string
  readonly tier: PermissionTier
  /** Exact equality for each specified top-level argument; omitted keys are unrestricted. */
  readonly constraints: JsonObject
  readonly expires_at: number
  readonly task_id?: string
  readonly created_at: number
  revoked_at?: number
}

/** Trusted runtime state, never a model tool. One runtime owns this append-only ledger. */
export class AuthorizationStore {
  private readonly grants = new Map<string, PermissionGrant>()
  private readonly epochs = new Map<string, number>()

  constructor(readonly path: string) {
    mkdirSync(dirname(path), { recursive: true, mode: 0o700 })
    if (existsSync(path)) {
      for (const line of readFileSync(path, 'utf8').split('\n')) {
        if (!line.trim()) continue
        this.apply(JSON.parse(line) as JsonObject)
      }
    }
  }

  epoch(sessionId: string): number { return this.epochs.get(sessionId) ?? 0 }

  sessions(): string[] { return [...new Set([...this.grants.values()].map(g => g.session_id))] }

  list(sessionId: string): PermissionGrant[] {
    return [...this.grants.values()].filter(g => g.session_id === sessionId)
      .map(g => structuredClone(g))
  }

  grant(input: JsonObject, now = Date.now()): PermissionGrant {
    const sessionId = text(input.session_id, 'session_id')
    const capability = text(input.capability_id, 'capability_id')
    if (!PERMISSION_TIERS.includes(input.tier as PermissionTier)) throw new Error('Invalid permission tier')
    if (typeof input.expires_at !== 'number' || !Number.isSafeInteger(input.expires_at)
      || input.expires_at <= now) throw new Error('expires_at must be a future Unix millisecond timestamp')
    const constraints = input.constraints ?? {}
    if (!isObject(constraints) || !isJsonValue(constraints)) throw new Error('constraints must be a JSON object')
    const grant: PermissionGrant = {
      id: `grant_${randomUUID()}`, session_id: sessionId, capability_id: capability,
      tier: input.tier as PermissionTier, constraints: structuredClone(constraints),
      expires_at: input.expires_at, created_at: now,
      ...(input.task_id === undefined ? {} : { task_id: text(input.task_id, 'task_id') }),
    }
    this.commit({ type: 'grant', grant: grant as unknown as JsonObject })
    return structuredClone(grant)
  }

  revoke(sessionId: string, id: string, now = Date.now()): boolean {
    const grant = this.grants.get(id)
    if (!grant || grant.session_id !== sessionId || grant.revoked_at !== undefined) return false
    this.commit({ type: 'revoke', session_id: sessionId, grant_id: id, time: now })
    return true
  }

  revokeSession(sessionId: string, now = Date.now()): void {
    this.commit({ type: 'revoke_session', session_id: text(sessionId, 'session_id'), time: now })
  }

  closeTask(taskId: string): void {
    for (const grant of this.grants.values()) {
      if (grant.task_id === taskId && grant.revoked_at === undefined) this.revoke(grant.session_id, grant.id)
    }
  }

  matching(sessionId: string, capability: string, tier: PermissionTier, args: JsonObject,
    taskOpen: (taskId: string) => boolean, now = Date.now()): PermissionGrant | undefined {
    return this.list(sessionId).find(g => this.valid(g.id, sessionId, taskOpen, now)
      && g.capability_id === capability
      && PERMISSION_TIERS.indexOf(g.tier) >= PERMISSION_TIERS.indexOf(tier)
      && Object.entries(g.constraints).every(([key, value]) => Object.hasOwn(args, key)
        && canonicalJson(args[key]!) === canonicalJson(value)))
  }

  valid(id: string, sessionId: string, taskOpen: (taskId: string) => boolean, now = Date.now()): boolean {
    const grant = this.grants.get(id)
    return !!grant && grant.session_id === sessionId && grant.revoked_at === undefined
      && grant.expires_at > now && (grant.task_id === undefined || taskOpen(grant.task_id))
  }

  private commit(event: JsonObject): void {
    // Persist first; a write failure must never create an in-memory permission.
    appendFileSync(this.path, JSON.stringify(event) + '\n', { encoding: 'utf8', mode: 0o600, flush: true })
    this.apply(event)
  }

  private apply(event: JsonObject): void {
    if (event.type === 'grant' && isObject(event.grant)) {
      const g = event.grant as unknown as PermissionGrant
      if (typeof g.id !== 'string' || typeof g.session_id !== 'string' || typeof g.capability_id !== 'string'
        || !PERMISSION_TIERS.includes(g.tier) || !isObject(g.constraints) || !Number.isSafeInteger(g.expires_at)
        || !Number.isSafeInteger(g.created_at) || (g.task_id !== undefined && typeof g.task_id !== 'string')
        || g.revoked_at !== undefined || this.grants.has(g.id)) throw new Error('Corrupt authorization ledger')
      this.grants.set(g.id, structuredClone(g))
      return
    }
    if ((event.type === 'revoke' || event.type === 'revoke_session') && typeof event.session_id === 'string'
      && typeof event.time === 'number' && Number.isSafeInteger(event.time)) {
      const targets = event.type === 'revoke_session' ? this.list(event.session_id)
        : [this.grants.get(String(event.grant_id))]
      if (targets.some(g => !g || g.session_id !== event.session_id)) throw new Error('Corrupt authorization revocation')
      for (const g of targets) this.grants.get(g!.id)!.revoked_at = event.time
      this.epochs.set(event.session_id, this.epoch(event.session_id) + 1)
      return
    }
    throw new Error('Corrupt authorization ledger')
  }
}

export function isObject(value: unknown): value is JsonObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function text(value: unknown, name: string): string {
  if (typeof value !== 'string' || !value.trim() || value.length > 300) throw new Error(`Invalid ${name}`)
  return value
}
