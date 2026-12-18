import { Context } from '@deepseek-ai/cordis'
import { observationMode, TEXT_OBSERVATION_GUIDANCE } from './observation-mode.js'
import { appfunctionSurface, NO_APPFUNCTIONS_GUIDANCE } from './appfunction-surface.js'
import { installNativeOperationsAblation, nativeOperations, nativeSubscriptions } from './native-operations.js'
import { installEventSourcesAblation } from './event-sources.js'
import { installTaskLayerAblation } from './task-layer.js'
import { modelRequestOptions, withRuntimeInstructionContext } from './model-options.js'
import z from '@deepseek-ai/schemastery'
import { AndroidLink, type LinkConfig } from './link.js'
import { QuerySessionService, type SessionConfig } from './sessions.js'
import { OsTools, type ToolsConfig } from './tools.js'
import { AndroidQuestions, type QuestionsConfig } from './questions.js'
import { AndroidToolInvoker, type InvokerConfig } from './invoker.js'
import { CapabilityProjectionService, ProjectionModeConfig, type ProjectionConfig } from './capabilities.js'
import { AppfnBridgeConfig, AppfnBridgeService } from './appfn-bridge.js'
import { ImageRetentionService, type ImageRetentionConfig } from './image-retention.js'
import { GuiObservationRetentionService, type GuiObservationRetentionConfig } from './gui-observation-retention.js'
import { installIntentReview } from './intent-review.js'
import { RuntimeContextRetentionService } from './runtime-context-retention.js'
import { installQuietCompletion } from './quiet-completion.js'
import { TrajectoryRecorder, type TrajectoryConfig } from './trajectory.js'
import { AgentClientService, type AgentClientConfig } from './client.js'
import { AndroidStateContextService } from './state.js'
import { AppfnToolDisclosureConfig, AppfnToolDisclosureService, type AppfnToolDisclosureConfig as AppfnToolDisclosureOptions } from './tool-disclosure.js'
import { LongTermMemoryService, MemoryConfig, type MemoryConfig as MemoryOptions } from './memory.js'
import { ModelArchive } from './model-archive.js'
import { ModelAccounting, accountingFile } from './model-accounting.js'
import { ModelRecoveryService } from './model-recovery.js'
import { join } from 'node:path'
import { SessionTaskService } from './tasks.js'
import { activationMode, type ActivationMode } from './rolling-poll.js'
import { AuthorizationConfig, installAuthorization, type AuthorizationConfig as AuthorizationOptions } from './authorization.js'

export * from './wire.js'
export * from './harness.js'
export * from './link.js'
export * from './sessions.js'
export * from './session-router.js'
export * from './tools.js'
export * from './questions.js'
export * from './invoker.js'
export * from './capabilities.js'
export * from './appfn-bridge.js'
export * from './calendar-facade.js'
export * from './image-retention.js'
export * from './gui-observation-retention.js'
export * from './trajectory.js'
export * from './client.js'
export * from './state.js'
export * from './tool-disclosure.js'
export * from './memory.js'
export * from './tasks.js'
export * from './authorization.js'
export * from './model-recovery.js'

export const name = 'dsh-osnative'
export const inject = [
  'agents',
  'sessions',
  'sessionQuery',
  'llm',
  'tools',
  'skills',
  'userQuestions',
  'attachments',
]

export interface Config extends LinkConfig, SessionConfig, ToolsConfig, QuestionsConfig, InvokerConfig, ProjectionConfig, ImageRetentionConfig, GuiObservationRetentionConfig, TrajectoryConfig, AgentClientConfig {
  readonly taskRoot?: string
  readonly activationMode?: ActivationMode
  readonly appfnAdbBridge?: AppfnBridgeConfig
  readonly appfnToolDisclosure?: AppfnToolDisclosureOptions
  readonly memory?: MemoryOptions
  readonly authorization?: AuthorizationOptions
}

export const Config: z<Config> = z.object({
  bindHost: z.string().default(process.env.OSA_LINK_BIND_HOST ?? '0.0.0.0'),
  port: z.number().step(1).min(1024).max(65535).default(37437),
  credentialEnv: z.string().default('OSA_ANDROID_SECRET'),
  pairingCodeEnv: z.string().default('OSA_PAIRING_CODE'),
  runtimeInstanceId: z.string(),
  maxFrameBytes: z.number().step(1).min(4096).max(4 * 1024 * 1024).default(512 * 1024),
  handshakeTimeoutMs: z.number().step(1).min(1_000).max(60_000).default(10_000),
  confirmationPolicy: z.union([z.const('all'), z.const('payments')]).default('all'),
  provider: z.string().default('osnative-model'),
  model: z.string().default('gpt-5.4'),
  sessionCwd: z.string(),
  taskRoot: z.string(),
  activationMode: z.union([z.const('standard'), z.const('rolling')]).default(activationMode()),
  maxQueryChars: z.number().step(1).min(256).max(64 * 1024).default(16 * 1024),
  maxEventSummaryChars: z.number().step(1).min(128).max(16 * 1024).default(4 * 1024),
  routeMaxCandidates: z.number().step(1).min(1).max(64).default(12),
  routeCandidateTextChars: z.number().step(1).min(40).max(2_000).default(240),
  routeTimeoutMs: z.number().step(1).min(1_000).max(5 * 60_000).default(60_000),
  reloadMaxSessions: z.number().step(1).min(1).max(64).default(12),
  lazySessionReload: z.boolean().default(false),
  callTimeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(90_000),
  timeoutMs: z.number().step(1).min(10_000).max(24 * 60 * 60_000).default(30 * 60_000),
  maxImageBytes: z.number().step(1).min(16 * 1024).max(2 * 1024 * 1024).default(300 * 1024),
  maxImagesPerResult: z.number().step(1).min(1).max(8).default(4),
  retryOnce: z.boolean().default(true),
  maxCapabilities: z.number().step(1).min(16).max(2_048).default(512),
  directToolTimeoutMs: z.number().step(1).min(1_000).max(10 * 60_000).default(90_000),
  projection: ProjectionModeConfig.default({}),
  keepRecentImages: z.number().step(1).min(0).max(64).default(2),
  keepRecentTrees: z.number().step(1).min(1).max(64).default(2),
  imageOffloadAt: z.number().step(1).min(0).max(128).default(5),
  treeOffloadAt: z.number().step(1).min(1).max(128).default(5),
  appfnAdbBridge: AppfnBridgeConfig.default({}),
  appfnToolDisclosure: AppfnToolDisclosureConfig.default({}),
  memory: MemoryConfig.default({}),
  authorization: AuthorizationConfig.default({}),
  trajectoryRoot: z.string(),
  clientBindHost: z.string().default(process.env.OSA_CLIENT_BIND_HOST ?? '127.0.0.1'),
  clientPort: z.number().step(1).min(1024).max(65535).default(37438),
  clientTokenPath: z.string(),
  portableSystemInstructions: z.boolean().default(false),
})

export function apply(ctx: Context, config: Config): void {
  // Reject a misspelled interface set before model execution.
  const nativeMode = nativeOperations()
  nativeSubscriptions() // Reject a misspelled subscription setting before model execution.
  installEventSourcesAblation(ctx) // Also rejects a misspelled OSA_EVENT_SOURCES.
  installTaskLayerAblation(ctx) // Also rejects a misspelled OSA_TASK_LAYER.
  installNativeOperationsAblation(ctx, nativeMode)
  // The native-operations guidance already covers missing App functions.
  if (appfunctionSurface() === 'none' && nativeMode === 'on') {
    ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
      const assembly = await next()
      return context.agent && ctx.osSessions.owns(context.agent)
        ? { ...assembly, contexts: [...assembly.contexts, { name: 'osnative:appfunction-surface', text: NO_APPFUNCTIONS_GUIDANCE }] }
        : assembly
    })
  }
  const mode = observationMode()
  if (mode === 'text') {
    ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
      const assembly = await next()
      return context.agent && ctx.osSessions.owns(context.agent)
        ? { ...assembly, contexts: [...assembly.contexts, { name: 'osnative:observation-mode', text: TEXT_OBSERVATION_GUIDANCE }] }
        : assembly
    })
  }
  const accounting = new ModelAccounting(
    accountingFile(config.trajectoryRoot ?? join(process.env.DSH_HOME ?? process.cwd(), 'runs')),
    new ModelArchive(process.env.OSA_TRAINING_DIR ?? join(process.env.DSH_HOME ?? process.cwd(), 'training')),
  )
  new ModelRecoveryService(ctx)
  installQuietCompletion(ctx)
  ctx.effect(() => () => accounting.dispose(), 'osnative.modelAccounting()')
  ctx.on('llm/stream', (options, next) => accounting.observe(options, next))
  if (config.portableSystemInstructions === true) {
    ctx.on('system-prompt/assemble', async (_assembly, context, next) => {
      const assembly = await next()
      return context.agent && ctx.osSessions.owns(context.agent)
        ? withRuntimeInstructionContext(assembly) : assembly
    })
  }
  const modelOptions = modelRequestOptions()
  ctx.on('agent/request', async (payload, next) => {
    const request = await next()
    return ctx.osSessions.owns(payload.agent) ? { ...request, ...modelOptions } : request
  })
  new AndroidLink(ctx, config)
  new SessionTaskService(ctx, config.taskRoot, config.activationMode)
  new QuerySessionService(ctx, config)
  new AndroidStateContextService(ctx)
  new AndroidToolInvoker(ctx, config)
  new AppfnBridgeService(ctx, config.appfnAdbBridge ?? {})
  new CapabilityProjectionService(ctx, config)
  new OsTools(ctx, config)
  new AndroidQuestions(ctx, config)
  // Disabled means no hooks, state files, prompts or additional device requests.
  installAuthorization(ctx, config.authorization, config.trajectoryRoot, config.timeoutMs)
  installIntentReview(ctx, config)
  new AppfnToolDisclosureService(ctx, config.appfnToolDisclosure ?? {})
  new ImageRetentionService(ctx, config)
  new GuiObservationRetentionService(ctx, config)
  new RuntimeContextRetentionService(ctx)
  new TrajectoryRecorder(ctx, config)
  new AgentClientService(ctx, config)
  new LongTermMemoryService(ctx, {
    ...(config.provider === undefined ? {} : { provider: config.provider }),
    ...(config.model === undefined ? {} : { model: config.model }),
    ...(config.trajectoryRoot === undefined ? {} : { trajectoryRoot: config.trajectoryRoot }),
    ...config.memory,
  })
}
