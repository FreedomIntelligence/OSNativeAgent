import { createHash, randomUUID } from 'node:crypto'
import { surfaceAllows } from './appfunction-surface.js'
import { appendFileSync, existsSync, mkdirSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { Context, Service } from '@deepseek-ai/cordis'
import type { ToolExecution, PreToolDecision, ToolRunContext } from '@deepseek-ai/dsh-tools'
import type { ApprovalOutcome, ApprovalRequest } from '@deepseek-ai/dsh-user-approval'
import z from '@deepseek-ai/schemastery'
import { AuthorizationStore, isObject, type PermissionTier } from './authorization-store.js'
import { SYSTEM_DEVICE_TOOL_CALL } from './calendar-facade.js'
import { canonicalJson, isJsonValue, type JsonObject } from './wire.js'
import type { CapabilityDescriptor } from './capabilities.js'
import { registerPromptSection } from './prompt-sections.js'
import './sessions.js'
import './tasks.js'
import './link.js'

declare module '@deepseek-ai/cordis' {
  interface Context { osAuthorization: AuthorizationService }
}

export interface AuthorizationConfig {
  readonly enabled?: boolean
  readonly allowObservation?: boolean
  readonly bypass?: boolean
  /**
   * Also run sensitive calls without approval, except calls that move money
   * (catalog sensitivity FINANCIAL). Payments stay confirmed by the user in the
   * payment App, and Android still guards the payment screen.
   */
  readonly bypassSensitive?: boolean
  readonly statePath?: string
}
export const AuthorizationConfig: z<AuthorizationConfig> = z.object({
  enabled: z.boolean().default(false),
  allowObservation: z.boolean().default(true),
  bypass: z.boolean().default(false),
  bypassSensitive: z.boolean().default(false),
  statePath: z.string(),
})

export function installAuthorization(ctx: Context, config: AuthorizationConfig = {}, trajectoryRoot?: string,
  timeoutMs?: number): AuthorizationService | undefined {
  if (config.enabled === true) return new AuthorizationService(ctx, config, trajectoryRoot, timeoutMs)
  // Cordis plugin contexts require a provided slot even for optional property reads.
  ctx.provide('osAuthorization', undefined)
  return undefined
}

interface Operation {
  capability: string
  args: JsonObject
  tier: PermissionTier
  /** Local context/permission interaction only; never a phone mutation. */
  control: boolean
  /** The catalog marks this call as moving money. */
  financial: boolean
}
interface Permit {
  operation: Operation
  fingerprint: string
  session: string
  epoch: number
  grantId?: string
}

const CONTROL_TOOLS = new Set([
  'ask_user_question', 'os_parse_datetime', 'os_search_tools', 'os_task_list',
  'os_task_read', 'os_task_create', 'os_task_update', 'os_session_read',
  'os_wait_for_event', 'os_monitor_register', 'os_monitor_remove', 'os_monitor_list', 'notify_user',
  'memory_recall', 'os_recall_images', 'skill',
])
type DeviceToolEntry = { name: string; side_effect: string; requires_user_presence?: boolean }
const DEVICE_CONTRACT = JSON.parse(readFileSync(new URL('../skills/os-system-tools/tool-contract.json', import.meta.url),
  'utf8')) as { entry_tools: DeviceToolEntry[]; groups: { tools: DeviceToolEntry[] }[] }
// Schema getters are reachable both directly and through the dispatcher; both are reads.
const DEVICE_SUBTOOLS = new Map([...DEVICE_CONTRACT.entry_tools, ...DEVICE_CONTRACT.groups.flatMap(group => group.tools)]
  .map(tool => [tool.name, {
    sideEffect: tool.side_effect, requiresUserPresence: tool.requires_user_presence === true, sensitivity: '',
  } as CapabilityDescriptor]))
const TOOL_ALIASES: Record<string, string> = {
  os_search_tools: 'os.search_tools', os_monitor_register: 'os.monitor.register',
  os_monitor_remove: 'os.monitor.remove', os_monitor_list: 'os.monitor.list',
}

/** Harness enforcement for trusted tool implementations; not a new Android permission principal. */
export class AuthorizationService extends Service {
  readonly store: AuthorizationStore
  private readonly permits = new Map<ToolExecution['token'], Permit>()
  private readonly pending = new Map<string, { exec: ToolExecution; operation: Operation }>()
  private readonly root: string
  private readonly chainHeads = new Map<string, string>()

  constructor(ctx: Context, readonly config: AuthorizationConfig, trajectoryRoot?: string,
    private readonly questionTimeoutMs = 30 * 60_000) {
    super(ctx, 'osAuthorization')
    registerPromptSection(ctx, 'osnative:authorization')
    this.root = resolve(trajectoryRoot ?? join(process.env.DSH_HOME ?? process.cwd(), 'runs'))
    this.store = new AuthorizationStore(config.statePath ?? join(this.root, '_authorization', 'grants.jsonl'))
    ctx.on('tools/pre-execute', async (exec, next) => {
      const prior = await next()
      if (!this.owns(exec) || prior.kind === 'deny') return prior
      const decision = await this.authorize(exec)
      return decision.kind === 'allow' ? prior : decision
    })
    ctx.tools.guard(exec => this.owns(exec) ? this.checkExecution(exec) : undefined)
    ctx.on('approval/request', async (request, next) => {
      const pending = this.pending.get(this.key(String(request.agent.id), String(request.callId)))
      return pending && request.toolName === pending.exec.name ? this.answer(request, pending) : next()
    })
    ctx.on('tools/result', (exec, result) => {
      if (!this.owns(exec)) return
      try {
        this.audit(exec, { event: 'result', is_error: result.isError,
          error_code: result.isError ? result.error.info?.code ?? null : null,
          status: !result.isError && isObject(result.value) ? result.value.status ?? null : null })
      } finally { this.permits.delete(exec.token) }
    })
    ctx.on('session/event', (session, event) => {
      if (event.type !== 'turn/end') return
      for (const [token, permit] of this.permits) if (permit.session === String(session.id)) this.permits.delete(token)
    })
  }

  private owns(exec: Readonly<ToolExecution>): boolean { return this.ctx.osSessions.owns(exec.agent) }

  operation(exec: Readonly<ToolExecution>): Operation {
    if (!isObject(exec.arguments) || !isJsonValue(exec.arguments)) throw new Error('Invalid permission arguments')
    let args = exec.arguments
    const catalog = this.ctx.osCapabilities?.list() ?? []
    const descriptor = catalog.find(d => d.toolName === exec.name)
    let capability = descriptor?.capabilityId ?? TOOL_ALIASES[exec.name] ?? exec.name
    if (exec.name === 'os_call') {
      if (typeof args.capability_id !== 'string' || !isObject(args.arguments)) throw new Error('Invalid os_call target')
      capability = args.capability_id
      args = args.arguments
    }
    let current = catalog.find(d => d.capabilityId === capability)
    // The dispatcher is not a read-only schema getter. Authorize its actual child.
    if (capability === SYSTEM_DEVICE_TOOL_CALL) {
      if (typeof args.toolName !== 'string' || !isObject(args.arguments)) throw new Error('Invalid device tool target')
      capability += '#' + args.toolName
      current = DEVICE_SUBTOOLS.get(args.toolName)
      args = args.arguments
    }
    const control = CONTROL_TOOLS.has(exec.name) || capability === 'os.search_tools'
    const financial = !control && (current?.sensitivity ?? '').split(',').some(label => label.trim().toUpperCase() === 'FINANCIAL')
    return { capability, args, control, financial, tier: control ? 'observe' : classifyPermission(current, args) }
  }

  private async authorize(exec: ToolExecution): Promise<PreToolDecision> {
    try {
      const operation = this.operation(exec)
      if (!surfaceAllows(operation.capability)) return this.deny(exec, 'APPFUNCTION_OUTSIDE_SURFACE')
      const session = String(exec.agent!.id)
      const permit: Permit = { operation, session, epoch: this.store.epoch(session), fingerprint: fingerprint(exec, operation) }
      const grant = this.store.matching(session, operation.capability, operation.tier, operation.args,
        taskId => this.taskOpen(taskId))
      if (grant) permit.grantId = grant.id
      const observed = operation.tier === 'observe' && this.config.allowObservation !== false
      const bypassed = !operation.control && !grant && !observed && this.config.bypass === true
        && (operation.tier === 'change' || (operation.tier === 'sensitive' && this.config.bypassSensitive === true && !operation.financial))
      if (!operation.control && !grant && !observed && !bypassed) {
        const approval = this.ctx.get('approval')
        if (!approval) return this.deny(exec, 'APPROVAL_UNAVAILABLE')
        const key = this.key(session, String(exec.callId))
        if (this.pending.has(key)) return this.deny(exec, 'DUPLICATE_APPROVAL_CALL')
        this.pending.set(key, { exec, operation })
        let outcome: ApprovalOutcome
        try {
          outcome = await approval.request({ agent: exec.agent!, toolName: exec.name, callId: exec.callId,
            reason: `Permission required: ${operation.tier}; ${operation.capability}`, signal: exec.signal })
        } finally { this.pending.delete(key) }
        if (outcome !== 'allowed-once') return this.deny(exec, 'APPROVAL_' + outcome.toUpperCase())
      }
      this.permits.set(exec.token, permit)
      const reason = this.checkExecution(exec)
      if (reason) { this.permits.delete(exec.token); return this.deny(exec, reason) }
      this.audit(exec, { event: 'allow', capability_id: operation.capability, tier: operation.tier,
        argument_digest: hash(operation.args), grant_id: permit.grantId ?? null,
        basis: grant ? 'grant' : operation.control ? 'context_tool' : observed ? 'observation_policy'
          : bypassed ? 'bypass' : 'approved_once' })
      return { kind: 'allow' }
    } catch {
      this.permits.delete(exec.token)
      return this.deny(exec, 'AUTHORIZATION_UNAVAILABLE')
    }
  }

  /** Recheck immediately before device dispatch and every existing retry. No new approval is inferred. */
  checkExecution(exec: Readonly<ToolExecution> | ToolRunContext): string | undefined {
    const permit = this.permits.get(exec.token)
    if (!permit) return 'AUTHORIZATION_REQUIRED'
    if (exec.signal.aborted) return 'AUTHORIZATION_CANCELLED'
    let operation: Operation
    try { operation = this.operation(exec) } catch { return 'AUTHORIZATION_ARGUMENTS_CHANGED' }
    if (fingerprint(exec, operation) !== permit.fingerprint) return 'AUTHORIZATION_ARGUMENTS_CHANGED'
    if (!operation.control && this.store.epoch(permit.session) !== permit.epoch) return 'AUTHORIZATION_REVOKED'
    if (permit.grantId && !this.store.valid(permit.grantId, permit.session, task => this.taskOpen(task))) {
      return 'AUTHORIZATION_EXPIRED_OR_REVOKED'
    }
    return undefined
  }

  /** Authenticated operator API only. Never registered in the model's tool catalog. */
  manage(body: JsonObject): JsonObject {
    if (Object.keys(body).some(key => !['operation', 'session_id', 'capability_id', 'tier', 'constraints',
      'expires_at', 'task_id', 'grant_id'].includes(key))) throw new Error('Unknown authorization field')
    const session = body.session_id
    if (typeof session !== 'string' || !/^osa_[A-Za-z0-9-]{8,116}$/u.test(session)) throw new Error('Invalid session_id')
    if (body.operation === 'list') return { enabled: true, grants: this.store.list(session) as unknown as JsonObject[] }
    if (body.operation === 'grant') {
      if (body.task_id !== undefined && (typeof body.task_id !== 'string' || !this.taskOpen(body.task_id))) {
        throw new Error('Grant task must exist and be open')
      }
      return { grant: this.store.grant(body) as unknown as JsonObject }
    }
    if (body.operation === 'revoke' && typeof body.grant_id === 'string') {
      return { revoked: this.store.revoke(session, body.grant_id) }
    }
    if (body.operation === 'revoke_session') {
      this.store.revokeSession(session)
      return { revoked: true }
    }
    throw new Error('Invalid authorization operation')
  }

  taskClosed(taskId: string): void {
    const sessions = this.store.sessions().filter(session => this.store.list(session)
      .some(grant => grant.task_id === taskId && grant.revoked_at === undefined))
    this.store.closeTask(taskId)
    // Android drops the confirmation waivers it granted for this task.
    for (const session of sessions) {
      void this.ctx.osAndroid?.request('task.revoke', { session_id: session, task_id: taskId }, ['task.revoked'], { timeoutMs: 10_000 })
        .catch(() => undefined)
    }
  }



  /**
   * Operations the user approved for each task that are still in force, by
   * task id. The task directory shows these so a later activation sees the
   * approval even after its own history was condensed.
   */
  taskAuthorizations(now = Date.now()): Map<string, string[]> {
    const byTask = new Map<string, Set<string>>()
    for (const session of this.store.sessions()) {
      for (const grant of this.store.list(session)) {
        if (!grant.task_id || grant.revoked_at !== undefined || grant.expires_at <= now) continue
        const name = grant.capability_id.split('#').at(-1)!.split('/').at(-1)!
        byTask.set(grant.task_id, (byTask.get(grant.task_id) ?? new Set()).add(name))
      }
    }
    return new Map([...byTask].map(([task, names]) => [task, [...names].sort()]))
  }

  /** Reset revokes permissions without deleting the historical ledger or audit. */
  clear(): void {
    const sessions = new Set([...this.store.sessions(), ...[...this.permits.values()].map(p => p.session),
      ...[...this.pending.values()].map(p => String(p.exec.agent!.id))])
    for (const session of sessions) this.store.revokeSession(session)
    this.permits.clear()
  }

  private taskOpen(taskId: string): boolean {
    try { return !['completed', 'cancelled'].includes(this.ctx.osTasks.store.read(taskId).status) }
    catch { return false }
  }

  private async answer(request: ApprovalRequest, pending: { exec: ToolExecution; operation: Operation }): Promise<ApprovalOutcome> {
    const { exec, operation } = pending
    if (request.signal?.aborted) return 'cancelled'
    const parameters = canonicalJson(operation.args)
    // Never approve a truncated payload. The user must be able to review the actual arguments.
    if (parameters.length > 12_000) return 'unavailable'
    const questionId = `permission_${randomUUID()}`
    const questions: JsonObject[] = [{ id: 'permission', question: `Allow this ${operation.tier} operation once?`,
      detail: `${operation.capability}\n\n${parameters}`, multi_select: false,
      options: [{ label: 'Reject' }, { label: 'Allow once' }] }]
    const digest = hash({ questions })
    try {
      const response = await this.ctx.osAndroid.request('ask_user', {
        question_id: questionId, session_id: String(exec.agent!.id), call_id: String(exec.callId),
        questions, payload_digest: digest, expires_at: new Date(Date.now() + this.questionTimeoutMs).toISOString(),
      }, ['user.answer', 'user.cancelled'], { signal: exec.signal, timeoutMs: this.questionTimeoutMs })
      if (exec.signal.aborted || response.type === 'user.cancelled') return 'cancelled'
      if (response.body.question_id !== questionId || response.body.payload_digest !== digest) return 'rejected'
      const answers = response.body.answers
      if (!Array.isArray(answers) || answers.length !== 1 || !isObject(answers[0])) return 'rejected'
      const answer = answers[0]
      return answer.id === 'permission' && Array.isArray(answer.selected) && answer.selected.length === 1
        && answer.selected[0] === 'Allow once' && !answer.custom ? 'allowed-once' : 'rejected'
    } catch { return exec.signal.aborted ? 'cancelled' : 'unavailable' }
  }

  private deny(exec: ToolExecution, reason: string): PreToolDecision {
    this.audit(exec, { event: 'deny', reason })
    return { kind: 'deny', reason }
  }

  private audit(exec: Readonly<ToolExecution>, data: JsonObject): void {
    const session = String(exec.agent?.id)
    if (!/^osa_[A-Za-z0-9-]{8,116}$/u.test(session)) throw new Error('Invalid authorization audit session')
    const directory = join(this.root, session)
    mkdirSync(directory, { recursive: true, mode: 0o700 })
    const path = join(directory, 'authorization.jsonl')
    const previous = this.chainHeads.get(session) ?? chainHead(path)
    const row: JsonObject = { time: new Date().toISOString(), session_id: session, call_id: String(exec.callId),
      tool: exec.name, ...data, previous_hash: previous }
    const chain = createHash('sha256').update(previous + canonicalJson(row)).digest('hex')
    appendFileSync(path, JSON.stringify({ ...row, chain_hash: chain }) + '\n', { encoding: 'utf8', mode: 0o600, flush: true })
    this.chainHeads.set(session, chain)
  }

  private key(session: string, call: string): string { return `${session}\0${call}` }
}

export function classifyPermission(descriptor: CapabilityDescriptor | undefined, args: JsonObject): PermissionTier {
  if (!descriptor || descriptor.requiresUserPresence || descriptor.sideEffect === 'irreversible') return 'sensitive'
  if (descriptor.sensitivity.split(',').some(label => label.trim().toUpperCase() === 'FINANCIAL')) return 'sensitive'
  if (descriptor.sideEffect === 'none') return 'observe'
  if (descriptor.sideEffect === 'reversible') return 'change'
  return 'sensitive'
}

function chainHead(path: string): string {
  if (!existsSync(path)) return '0'.repeat(64)
  const last = readFileSync(path, 'utf8').trimEnd().split('\n').at(-1)
  if (!last) return '0'.repeat(64)
  const head = (JSON.parse(last) as JsonObject).chain_hash
  if (typeof head !== 'string') throw new Error('Authorization audit chain is broken')
  return head
}

function hash(value: JsonObject): string { return createHash('sha256').update(canonicalJson(value)).digest('hex') }
function fingerprint(exec: Readonly<ToolExecution>, operation: Operation): string {
  return hash({ session: String(exec.agent?.id), name: exec.name, capability: operation.capability,
    args: operation.args, tier: operation.tier })
}
