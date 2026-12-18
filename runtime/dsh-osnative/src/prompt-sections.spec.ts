import { Context } from '@deepseek-ai/cordis'
import { describe, expect, it, vi } from 'vitest'
import { PROMPT_SECTION_ORDERS, registerPromptSection } from './prompt-sections.js'

describe('runtime prompt sections', () => {
  it('registers each section with its fixed order after the persona', () => {
    const ctx = new Context()
    const section = vi.fn()
    ctx.provide('systemPrompt', { section })
    for (const name of Object.keys(PROMPT_SECTION_ORDERS) as (keyof typeof PROMPT_SECTION_ORDERS)[]) {
      registerPromptSection(ctx, name)
    }
    expect(section.mock.calls.map(([value]) => [value.name, value.order])).toEqual(Object.entries(PROMPT_SECTION_ORDERS))
    expect(section.mock.calls.every(([value]) => value.order > 0 && value.order < 190 && value.text.trim())).toBe(true)
  })

  it('keeps working without a prompt registry', () => {
    expect(() => registerPromptSection(new Context(), 'osnative:user')).not.toThrow()
  })
})

describe('prompt section text', () => {
  it('never contains a double-brace sequence the system prompt would read as a variable', async () => {
    const sections = await import('./prompt-sections.js')
    for (const text of [sections.DELEGATIONS_SECTION, sections.PHONE_SECTION, sections.USER_SECTION, sections.AUTHORIZATION_SECTION]) {
      expect(text).not.toMatch(/\{\{/u)
    }
  })
})
