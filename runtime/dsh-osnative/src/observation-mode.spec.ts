import { describe, expect, it } from 'vitest'
import { Context } from '@deepseek-ai/cordis'
import { LlmAdapter, LlmRuntime, CallId, createUserMessage, contentHasImage, type GenerateOptions, type StreamChunk } from '@deepseek-ai/dsh-llm'
import { observationMode } from './observation-mode.js'

describe('observation mode', () => {
  it('defaults to hybrid and accepts both explicit modes and legacy input', () => {
    expect(observationMode({})).toBe('hybrid')
    expect(observationMode({ OSA_OBSERVATION_MODE: 'hybrid' })).toBe('hybrid')
    expect(observationMode({ OSA_OBSERVATION_MODE: 'text' })).toBe('text')
    expect(observationMode({ OSA_MODEL_INPUT: 'text' })).toBe('text')
    expect(observationMode({ OSA_MODEL_INPUT: 'text,image' })).toBe('hybrid')
  })
  it.each([
    { OSA_OBSERVATION_MODE: 'invalid' }, { OSA_MODEL_INPUT: 'image' },
    { OSA_OBSERVATION_MODE: 'text', OSA_MODEL_INPUT: 'text,image' },
  ])('rejects invalid or contradictory configuration', env => {
    expect(() => observationMode(env)).toThrow()
  })

  it.each([undefined, 'text', 'hybrid'] as const)('projects existing image history at the real LLM boundary: %s', async setting => {
    const mode = observationMode(setting === undefined ? {} : { OSA_OBSERVATION_MODE: setting })
    const seen: GenerateOptions[] = []
    class CaptureAdapter extends LlmAdapter {
      override async resolveModel(provider: string, model: string) {
        return { provider, id: model, name: model, inputModalities: mode === 'text' ? ['text'] : ['text', 'image'] }
      }
      async *stream(options: GenerateOptions): AsyncIterable<StreamChunk> {
        seen.push(options)
      }
    }
    const ctx = new Context()
    const llm = new LlmRuntime(ctx)
    llm.registerAdapter(['test'], new CaptureAdapter())
    const image = { type: 'image' as const, attachment: {
      attachmentId: 'saved-image', mediaType: 'image/jpeg' as const, bytes: 4, width: 1, height: 1,
    } }
    const message = createUserMessage({ source: { kind: 'user' }, content: [
      { type: 'text', text: 'Read this UI' }, image,
      { type: 'tool-result', callId: CallId('old-tool'), content: [image] },
    ] })
    const chunks = []
    for await (const chunk of llm.stream({ provider: 'test', model: 'test', messages: [message], signal: new AbortController().signal })) chunks.push(chunk)
    expect(seen, JSON.stringify(chunks)).toHaveLength(1)
    expect(contentHasImage(seen[0]!.messages[0]!.content)).toBe(mode === 'hybrid')
    expect(contentHasImage(message.content)).toBe(true)
    expect(seen[0]!.messages[0]!.content[0]).toEqual({ type: 'text', text: 'Read this UI' })
  })
})
