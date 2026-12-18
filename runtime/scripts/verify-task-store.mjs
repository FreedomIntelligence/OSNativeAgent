import assert from 'node:assert/strict'
import { mkdtempSync, readdirSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { createRequire } from 'node:module'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { spawnSync } from 'node:child_process'
import { Context } from '@deepseek-ai/cordis'
import { CallId } from '@deepseek-ai/dsh-llm'
import { ToolRuntime } from '@deepseek-ai/dsh-tools'
import { SessionTaskService, SessionTaskStore } from '../dsh-osnative/lib/tasks.js'
import { OsTools } from '../dsh-osnative/lib/tools.js'
import { TASK_TOOL_CONTRACT, assertRuntimeToolsAvailable } from '../dsh-osnative/lib/runtime-tool-contract.js'
import { DshSessionRoutingBackend } from '../dsh-osnative/lib/session-router.js'

const file = fileURLToPath(import.meta.url)
if (process.argv[2] === '--read-from-disk') {
  const store = new SessionTaskStore(process.argv[3])
  assert.equal(store.list().length, 30)
  assert.equal(store.read(store.list()[0].task_id).markdown.length, 16000)
  process.stdout.write(JSON.stringify({ open_tasks: 30, full_markdown_preserved: true }))
} else {
  const runtimeRoot = dirname(dirname(file))
  const root = mkdtempSync(join(tmpdir(), 'osnative-task-verification-'))
  const ctx = new Context()
  const owner = 'osa_task-verification-01'
  const otherSession = 'osa_task-verification-02'
  ctx.provide('systemPrompt', { tools: () => {} })
  ctx.provide('osSessions', { owns: agent => [owner, otherSession].includes(agent?.id) })
  new ToolRuntime(ctx)
  const tasks = new SessionTaskService(ctx, root)
  new OsTools(ctx, {})
  assertRuntimeToolsAvailable(TASK_TOOL_CONTRACT, name => ctx.tools.get(name))
  const require = createRequire(import.meta.url)
  const dshRequire = createRequire(require.resolve('@deepseek-ai/dsh/package.json'))
  const skillModule = await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill')))
  const filesystemModule = await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill-filesystem')))
  const registry = ctx.plugin(skillModule.default)
  await registry
  filesystemModule.apply.inject = filesystemModule.inject
  const provider = ctx.plugin(filesystemModule.apply, {
    includeDefaultRoots: false, customSkillDirs: [join(runtimeRoot, 'dsh-osnative/skills')], watch: false,
  })
  await provider
  try {
    const definition = await ctx.skills.get('task-management', { cwd: runtimeRoot })
    assert.equal(definition.metadata.osnative['runtime-tool-contract'], 'tool-contract.json')
    const execute = (name, args, callId = name, sessionId = owner) => ctx.tools.execute({
      name, arguments: args, callId, agent: { id: sessionId }, signal: new AbortController().signal,
    })
    for (let i = 0; i < 30; i++) {
      const result = await execute('os_task_create', {
        title: 'Verification responsibility ' + i, summary: 'Waiting for a future condition.',
        markdown: 'x'.repeat(16000),
      }, 'create-' + i)
      assert.equal(result.value.status, 'success')
    }
    const child = spawnSync(process.execPath, [file, '--read-from-disk', root], { encoding: 'utf8' })
    assert.equal(child.status, 0, child.stderr)
    assert.equal(JSON.parse(child.stdout).open_tasks, 30)
    const selected = tasks.store.list()[0]
    const inputs = []
    const responses = [
      { type: 'tool-call', id: CallId('skill-read'), name: 'skill', arguments: '{"name":"task-management"}' },
      { type: 'tool-call', id: CallId('task-read'), name: 'os_task_read', arguments: JSON.stringify({ task_id: selected.task_id }) },
      { type: 'text', text: JSON.stringify({ decision: 'resume', session_id: owner }) },
    ]
    // Scripted responses verify protocol plumbing, not semantic model quality.
    ctx.provide('llm', { async *stream(options) {
      inputs.push(options)
      const block = responses.shift()
      assert.ok(block, 'Unexpected routing model step')
      yield { type: 'block-start', index: 0, blockType: block.type }
      yield { type: 'block-end', index: 0, block }
      yield { type: 'usage', usage: { inputTokens: 10, outputTokens: 2 } }
      yield { type: 'finish', reason: { kind: block.type === 'text' ? 'stop' : 'tool-calls' } }
    } })
    ctx.provide('sessionQuery', { readSession: () => { throw new Error('Task discovery loaded a Session history') } })
    const router = new DshSessionRoutingBackend(ctx, { trajectoryRoot: join(root, 'runs'), sessionCwd: runtimeRoot })
    const candidates = await router.loadCandidates([owner])
    assert.equal(candidates.flatMap(item => item.tasks).length, 30)
    const route = await router.decide({ queryId: 'verification-query', text: 'Continue the earlier responsibility.', candidates })
    assert.equal(route.validationError, undefined)
    assert.deepEqual(route.decision, { decision: 'resume', sessionId: owner })
    assert.equal(inputs.length, 3)
    assert.equal(route.usage.inputTokens, 30)
    assert.ok(inputs.every(input => input.signal === inputs[0].signal && input.maxTokens === undefined))
    assert.equal(JSON.parse(route.attempts[1].reads[0].result).data.task_id, selected.task_id)
    const closed = await execute('os_task_update', {
      task_id: selected.task_id, expected_revision: 1, status: 'cancelled',
    }, 'cross-session-cancel', otherSession)
    assert.equal(closed.value.status, 'success')
    assert.equal(closed.value.data.revision, 2)
    assert.equal(tasks.store.read(selected.task_id).session_id, owner)
    const stale = await execute('os_task_update', { task_id: selected.task_id, expected_revision: 1, status: 'cancelled' })
    assert.equal(stale.value.error.code, 'TASK_REVISION_CONFLICT')
    assert.deepEqual(tasks.status(), { protocol: 'osnative-task-store-v1', task_count: 30, open_task_count: 29 })
    tasks.clear()
    assert.deepEqual(new SessionTaskStore(root).list(true), [])
    assert.equal(readdirSync(join(root, 'archive')).length, 1)
    assert.throws(() => tasks.store.read(selected.task_id))
    process.stdout.write(JSON.stringify({
      verified: true, scope: 'task store, real Skill/tool registry and scripted read-only routing',
      remote_model_requests: 0, tasks_created: 30, restored_in_second_process: true,
      scripted_routing_steps: inputs.length, stale_write_rejected: true,
      cross_session_write_allowed: true, original_context_preserved: true, archive_isolated: true,
    }) + '\n')
  } finally {
    await provider.dispose()
    await registry.dispose()
    rmSync(root, { recursive: true, force: true })
  }
}
