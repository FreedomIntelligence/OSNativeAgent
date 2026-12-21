import { realpathSync } from 'node:fs'
import { createRequire } from 'node:module'
import { pathToFileURL } from 'node:url'
import { describe, expect, it } from 'vitest'

// Exercise the actual dependency resolved by DSH, including its pinned patch.
const requireDsh = createRequire(realpathSync('node_modules/@deepseek-ai/dsh/package.json'))
const { apply } = await import(pathToFileURL(requireDsh.resolve('@deepseek-ai/dsh-repeat-tool-reminder')).href)

function detector() {
  const listeners = new Map<string, (...args: any[]) => Promise<any>>()
  apply({ on: (name: string, hook: (...args: any[]) => Promise<any>) => listeners.set(name, hook) }, {
    thresholds: [3, 5, 8], include: [], exclude: [], argumentsPreviewChars: 500,
  })
  return {
    async step(agent: object, turn: number, kind?: string) {
      const messages = kind ? [{ source: { kind } }] : []
      await listeners.get('agent/pre-step')!({ agent, turn, messages }, async () => ({ kind: 'continue', messages }))
    },
    async call(agent: object, args: unknown = { source: 'sensor' }, blocked = false) {
      return await listeners.get('tools/post-execute')!({ agent, name: 'read_current_state', arguments: args }, {},
        async () => blocked ? { kind: 'block', feedback: 'denied' } : { kind: 'continue' })
    },
  }
}

describe('repeat detection across event wakeups', () => {
  it('does not accumulate identical reads across fresh Android turns', async () => {
    const guard = detector(), agent = {}
    for (let turn = 1; turn <= 10; turn++) {
      await guard.step(agent, turn, turn === 1 ? 'android_query' : 'android_event')
      expect((await guard.call(agent)).additionalContexts).toBeUndefined()
    }
  })

  it('resets on the turn boundary even without a new user message', async () => {
    const guard = detector(), agent = {}
    for (let turn = 1; turn <= 4; turn++) {
      await guard.step(agent, turn)
      expect((await guard.call(agent)).additionalContexts).toBeUndefined()
      expect((await guard.call(agent)).additionalContexts).toBeUndefined()
    }
  })

  it('keeps the guard active within one turn despite OS state context updates', async () => {
    const guard = detector(), agent = {}
    await guard.step(agent, 1, 'android_query')
    for (let call = 1; call <= 5; call++) {
      await guard.step(agent, 1, 'android_os_state')
      const result = await guard.call(agent, call % 2 ? { a: 1, b: 2 } : { b: 2, a: 1 })
      expect(result.additionalContexts?.length ?? 0).toBe([3, 5].includes(call) ? 1 : 0)
      if (result.additionalContexts) {
        expect(result.additionalContexts[0].content[0].text).toContain('only to this turn')
      }
    }
  })

  it.each(['user', 'android_query', 'android_event'])('resets on fresh %s input within a turn', async kind => {
    const guard = detector(), agent = {}
    await guard.step(agent, 1)
    await guard.call(agent)
    await guard.call(agent)
    await guard.step(agent, 1, kind)
    expect((await guard.call(agent)).additionalContexts).toBeUndefined()
  })

  it('does not reset for its own plugin reminders or merge different agents', async () => {
    const guard = detector(), agent = {}, other = {}
    await guard.step(agent, 1)
    await guard.call(agent)
    await guard.call(agent)
    await guard.step(agent, 1, 'plugin')
    await guard.step(other, 1)
    expect((await guard.call(other)).additionalContexts).toBeUndefined()
    const blocked = await guard.call(agent, undefined, true)
    expect(blocked.kind).toBe('block')
    expect(blocked.feedback).toBe('denied')
    expect(blocked.additionalContexts).toHaveLength(1)
  })
})
