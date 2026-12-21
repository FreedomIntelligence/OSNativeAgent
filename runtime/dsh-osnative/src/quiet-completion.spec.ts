import { describe, expect, it } from 'vitest'
import type { StreamChunk } from '@deepseek-ai/dsh-llm'
import { eventWakeupTurn, quietCompletion } from './quiet-completion.js'
import { EVENT_SILENT_COMPLETION } from './sessions.js'

async function collect(chunks: StreamChunk[]): Promise<StreamChunk[]> {
  const out: StreamChunk[] = []
  for await (const chunk of quietCompletion((async function* () { yield* chunks })())) out.push(chunk)
  return out
}

const replay = (stopReason: string, blocks: object[] = []) =>
  ({ response: { kind: 'pi-ai', version: 2, stopReason }, blocks }) as never
const empty = (stopReason = 'stop'): StreamChunk => ({ type: 'finish',
  reason: { kind: 'error', failure: { code: 'EMPTY_RESPONSE', message: 'completed response with no content' } },
  replayState: replay(stopReason) } as StreamChunk)

describe('quiet completion', () => {
  it('turns a completed stop with no content into the silent completion', async () => {
    const out = await collect([{ type: 'usage', usage: { inputTokens: 1, outputTokens: 30 } }, empty()])
    expect(out.map(chunk => chunk.type)).toEqual(['usage', 'block-start', 'text-delta', 'block-end', 'finish'])
    expect(out[3]).toMatchObject({ type: 'block-end', index: 0, block: { type: 'text', text: EVENT_SILENT_COMPLETION } })
    expect(out[4]).toMatchObject({ type: 'finish', reason: { kind: 'stop' }, replayState: { blocks: [{ type: 'text' }] } })
  })

  it('keeps other failures and partial content as they are', async () => {
    const transport = { type: 'finish', reason: { kind: 'error', failure: { code: 'TRANSPORT', message: 'x' } } } as StreamChunk
    expect(await collect([transport])).toEqual([transport])
    expect(await collect([empty('length')])).toEqual([empty('length')])
    const withText: StreamChunk[] = [{ type: 'block-start', index: 0, blockType: 'text' }, empty()]
    expect(await collect(withText)).toEqual(withText)
  })

  it('applies only to turns started by an Android event', () => {
    const turn = { type: 'turn/start', data: { turn: 2 } }
    const message = (kind: string) => ({ type: 'user/message', data: { source: { kind } } })
    expect(eventWakeupTurn([turn, message('android_event')] as never)).toBe(true)
    expect(eventWakeupTurn([turn, message('android_event'), message('android_monitor_recovery')] as never)).toBe(true)
    expect(eventWakeupTurn([turn, message('android_query')] as never)).toBe(false)
    expect(eventWakeupTurn([turn, message('android_event'), message('android_query')] as never)).toBe(false)
    expect(eventWakeupTurn([message('android_event'), turn, message('android_query')] as never)).toBe(false)
    expect(eventWakeupTurn([] as never)).toBe(false)
  })
})
