import { afterEach, describe, expect, it, vi } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime } from '@deepseek-ai/dsh-tools'
import { SkillRegistry, isModelInvocable } from '@deepseek-ai/dsh-skill'
import { AssistantSessionRouter } from './sessions.js'
import { OsTools } from './tools.js'
import { DELEGATIONS_SECTION, DELEGATIONS_WITHOUT_TASKS_SECTION, registerPromptSection } from './prompt-sections.js'
import { installTaskLayerAblation, NO_TASK_LAYER_GUIDANCE, taskLayer, taskLayerMetadata, waitWithoutTasks } from './task-layer.js'

describe('task-layer ablation', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('is on by default', () => {
    expect(taskLayer({})).toBe('on')
    expect(() => taskLayer({ OSA_TASK_LAYER: 'of' })).toThrow('OSA_TASK_LAYER')
    expect(taskLayerMetadata()).toEqual({ mode: 'on' })
  })

  it('off routes every message to the one existing Session without a routing model call', async () => {
    vi.stubEnv('OSA_TASK_LAYER', 'off')
    const decide = vi.fn()
    const audit = vi.fn()
    const router = new AssistantSessionRouter({ loadCandidates: vi.fn(async () => []), decide, audit } as never)
    const first = await router.resolve(undefined, 'q-1', 'Book the airport ride.')
    expect(first.kind).toBe('session_created')
    const second = await router.resolve(undefined, 'q-2', 'Also watch the hotel price.')
    const third = await router.resolve(undefined, 'q-3', 'Cancel the ride.')
    expect([second.sessionId, third.sessionId]).toEqual([first.sessionId, first.sessionId])
    expect(second.kind).toBe('session_resumed')
    expect(decide).not.toHaveBeenCalled()
    expect(audit).toHaveBeenLastCalledWith(expect.objectContaining({ strategy: 'single_session', selectedSessionId: first.sessionId }))
  })

  it('on still asks the routing model once a Session exists', async () => {
    const decide = vi.fn(async () => ({ decision: { decision: 'new' }, provider: 't', model: 't', rawOutput: '{}' }))
    const router = new AssistantSessionRouter({ loadCandidates: async () => [{ sessionId: 'osa_x', title: 'x', mostRecent: true, lastActivityAt: 1 }], decide, audit: vi.fn() } as never)
    await router.resolve(undefined, 'q-1', 'first')
    await router.resolve(undefined, 'q-2', 'second')
    expect(decide).toHaveBeenCalled()
  })

  it('off registers no task record tools and a task-free wait', () => {
    vi.stubEnv('OSA_TASK_LAYER', 'off')
    const ctx = new Context()
    ctx.provide('systemPrompt', { tools: () => undefined, section: () => undefined })
    new ToolRuntime(ctx)
    new OsTools(ctx, {})
    const tools = (ctx as any).tools
    for (const name of ['os_task_create', 'os_task_list', 'os_task_read', 'os_task_update']) expect(tools.get(name), name).toBeUndefined()
    const wait = tools.get('os_wait_for_event')
    expect(wait.parameters.required).toEqual(['monitor_ids'])
    expect(tools.get('os_session_read')).toBeDefined()
  })

  it('on keeps the task tools and the task wait', () => {
    const ctx = new Context()
    ctx.provide('systemPrompt', { tools: () => undefined, section: () => undefined })
    new ToolRuntime(ctx)
    new OsTools(ctx, {})
    const tools = (ctx as any).tools
    expect(tools.get('os_task_create')).toBeDefined()
    expect(tools.get('os_wait_for_event').parameters.required).toEqual(['task_ids', 'monitor_ids'])
  })

  it('off swaps the delegation rules, hides task-management and adds the guidance', async () => {
    vi.stubEnv('OSA_TASK_LAYER', 'off')
    const section = vi.fn()
    const sections = new Context()
    sections.provide('systemPrompt', { section })
    registerPromptSection(sections, 'osnative:delegations')
    expect(section.mock.calls[0][0].text).toBe(DELEGATIONS_WITHOUT_TASKS_SECTION)
    expect(DELEGATIONS_WITHOUT_TASKS_SECTION).not.toMatch(/os_task_|task_ids/)
    vi.stubEnv('OSA_TASK_LAYER', 'on')
    registerPromptSection(sections, 'osnative:delegations')
    expect(section.mock.calls[1][0].text).toBe(DELEGATIONS_SECTION)

    const ctx = new Context()
    const registry = new SkillRegistry(ctx)
    ctx.provide('osSessions', { owns: () => true })
    registry.registerProvider(() => ({
      name: 'filesystem',
      list: async () => ['task-management', 'event-monitoring'].map(name => ({ name, description: name, source: 'custom',
        provider: 'filesystem', rank: 300, locator: name, invocation: { modelInvocable: true, userInvocable: true } })),
      get: async () => undefined,
    }) as never)
    installTaskLayerAblation(ctx, 'off')
    await new Promise(resolve => setTimeout(resolve, 0))
    expect((await registry.list()).filter(isModelInvocable).map(s => s.name)).toEqual(['event-monitoring'])
    const assembled: any = await ctx.serial('system-prompt/assemble' as never, { contexts: [] } as never, { agent: {} } as never,
      (async () => ({ contexts: [] })) as never)
    expect(assembled.contexts).toEqual([{ name: 'osnative:task-layer', text: NO_TASK_LAYER_GUIDANCE }])
  })

  it('the task-free wait concludes the turn only for live monitors', async () => {
    const ctx = new Context()
    ctx.provide('osSessions', { owns: () => true })
    const now = Date.parse('2027-07-10T10:00:00Z')
    ctx.provide('osInvoker', { invoke: async (capability: string) => capability === 'os.monitor.list'
      ? { status: 'success', data: { monitors: [
        { monitor_id: 'm-live', enabled: true, source: 'notification' },
        { monitor_id: 'm-past', enabled: true, source: 'time', filter: { deadline_at: now - 1 } },
      ] } }
      : { status: 'success', data: { time_locale: { time: '2027-07-10T10:00:00Z' } } } })
    const concludeTurn = vi.fn()
    const exec = { agent: { id: 'osa_s' }, callId: 'c1', signal: new AbortController().signal, concludeTurn } as never
    expect(await waitWithoutTasks(ctx, { monitor_ids: ['m-live'] }, exec)).toMatchObject({ status: 'success', backend: 'OSNATIVE_EVENT_WAIT', data: { turn_concluded: true } })
    expect(concludeTurn).toHaveBeenCalledTimes(1)
    expect(await waitWithoutTasks(ctx, { monitor_ids: ['m-past'] }, exec)).toMatchObject({ error: { code: 'WAIT_COVERAGE_UNVERIFIED' } })
    expect(concludeTurn).toHaveBeenCalledTimes(1)
  })
})
