import { describe, expect, it } from 'vitest'
import { modelRequestOptions, RUNTIME_INSTRUCTION_CONTEXT, withRuntimeInstructionContext } from './model-options.js'

describe('explicit model request configuration', () => {
  it('leaves omitted fields absent, preserving provider defaults', () => {
    expect(modelRequestOptions({})).toEqual({})
  })
  it('preserves zero temperature and reasoning but never forwards a legacy output cap', () => {
    expect(modelRequestOptions({ OSA_MODEL_TEMPERATURE: '0', OSA_MODEL_MAX_TOKENS: '4096', OSA_MODEL_REASONING_EFFORT: 'high' })).toEqual({ temperature: 0, reasoningEffort: 'high' })
  })
  it('applies the explicitly configured output budget', () => {
    expect(modelRequestOptions({ OSA_MODEL_MAX_OUTPUT_TOKENS: '16384' })).toEqual({ maxTokens: 16384 })
  })
  it.each(['', '0', '-1', '1.5', '1e4', 'NaN', '9007199254740992'])('rejects an invalid output budget %s', value => {
    expect(() => modelRequestOptions({ OSA_MODEL_MAX_OUTPUT_TOKENS: value })).toThrow()
  })
  it.each([{ OSA_MODEL_TEMPERATURE: 'NaN' }, { OSA_MODEL_TEMPERATURE: '' }, { OSA_MODEL_REASONING_EFFORT: 'unknown' }])('rejects malformed settings before model work', env => {
    expect(() => modelRequestOptions(env)).toThrow()
  })
})

describe('portable runtime instructions', () => {
  it('preserves system instructions, tools and variables while recording the same instruction templates in context', () => {
    const assembly = { sections: [{ name: 'persona', text: 'Use the device clock in {{timezone}}.' }],
      contexts: [{ name: 'policy', text: 'Read-only until authorized.' }],
      variables: { timezone: 'Asia/Shanghai' }, tools: [{ name: 'os_monitor_register' }] }
    const before = structuredClone(assembly)
    const result = withRuntimeInstructionContext(assembly)
    expect(result.contexts[0]).toEqual({ name: RUNTIME_INSTRUCTION_CONTEXT, text: assembly.sections[0]!.text })
    expect(result.sections).toBe(assembly.sections)
    expect(result.tools).toBe(assembly.tools)
    expect(result.variables).toBe(assembly.variables)
    expect(result.contexts[1]).toEqual(assembly.contexts[0])
    expect(assembly).toEqual(before)
  })

  it('replaces a changed instruction snapshot instead of accumulating stale copies', () => {
    const first = withRuntimeInstructionContext({ sections: [{ text: 'Old rules' }], contexts: [] })
    const next = withRuntimeInstructionContext({ ...first, sections: [{ text: 'New rules' }] })
    expect(next.contexts).toEqual([{ name: RUNTIME_INSTRUCTION_CONTEXT, text: 'New rules' }])
    expect(withRuntimeInstructionContext({ ...next, sections: [] }).contexts).toEqual([])
  })
})
