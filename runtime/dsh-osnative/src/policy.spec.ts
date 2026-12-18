import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

const readRelative = async (path: string): Promise<string> => await readFile(
  fileURLToPath(new URL(path, import.meta.url)),
  'utf8',
)
const compact = (value: string): string => value.replace(/\s+/g, ' ')
// The persona plus the sections that runtime components register.
const agentPrompt = async (): Promise<string> => compact((await Promise.all([
  readRelative('../../profile/cordis.patch.yml'), readRelative('./prompt-sections.ts'),
])).join('\n'))

describe('OS-native agent policy', () => {
  it('uses one ordinary fill entry point for literal and saved values', async () => {
    const persona = await agentPrompt()

    expect(persona).toContain(
      'When the user asks to use saved personal details in any visible App form',
    )
    expect(persona).toContain('gui_set_text')
    expect(persona).toContain('profile_field')
    expect(persona).toContain('system_personal_profile_list')
    expect(persona).toContain('routes the value source internally')
    expect(persona).toContain('no separate fill capability search is needed')
  })

  it('retries provider failures with the ordinary policy but fails closed on invalid model routes', async () => {
    const profile = await readRelative('../../profile/cordis.patch.yml')
    const persona = compact(profile)

    expect(persona).toContain('timeoutMs: 180000')
    expect(persona).toContain('streamIdleTimeoutMs: 180000')
    // Exercise the shipped environment-configurable policy, not an obsolete
    // literal spelling of its default timeout array.
    const expression = profile.match(/requestTimeoutsMs: !!js >-\n([\s\S]*?\}\)\(\))/u)?.[1]
    expect(expression).toBeDefined()
    const timeouts = (env: Record<string, string>) => Function('process', `return ${expression}`)({ env })
    expect(timeouts({})).toEqual([120000, ...Array(10).fill(150000)])
    expect(timeouts({ OSA_MODEL_MAX_RETRIES: '2', OSA_MODEL_FIRST_REQUEST_TIMEOUT_S: '10', OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: '20' }))
      .toEqual([10000, 20000, 20000])
    expect(() => timeouts({ OSA_MODEL_MAX_RETRIES: '-1' })).toThrow('Invalid OSA_MODEL_MAX_RETRIES')
    expect(() => timeouts({ OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: '0' })).toThrow('Invalid model request timeout')
    expect(persona).toContain('maxRetries: !!js Number(process.env.OSA_MODEL_MAX_RETRIES ?? 10)')
    expect(persona).toContain('initialDelayMs: 2000')
    expect(persona).toContain('maxDelayMs: 120000')
    expect(persona).toContain(
      'retryableCodes: [EMPTY_RESPONSE, RATE_LIMIT, SERVER, TIMEOUT, TRANSPORT, AUTH, CONTENT_FILTER]',
    )
    expect(persona).not.toContain('TRANSPORT, INVALID_REQUEST')
  })

  it('requires Android delivery for qualifying event wakeups', async () => {
    const [persona, tools] = await Promise.all([agentPrompt(), readRelative('./tools.ts')])

    expect(compact(persona)).toContain('notify_user before ending an event-wakeup turn')
    expect(compact(persona)).toContain('Ordinary assistant text in that background Session is not user delivery')
    expect(compact(persona)).toContain("Remain silent when the user's condition is not met")
    expect(compact(persona)).toContain('[os_event_silent_no_delivery]')
    expect(compact(persona)).toContain('never use it for an ordinary user query')
    expect(compact(tools)).toContain('ordinary assistant text in that Session is not user delivery')
  })

  it('uses the explicit Android waiting-user barrier for every user handoff', async () => {
    const persona = await agentPrompt()

    expect(persona).toContain('or a short user-takeover step')
    expect(persona).toContain('Never end an assistant text by asking the user to reply, confirm, tap, enable, or say "continue"')
    expect(persona).toContain('Session enters its explicit waiting-user barrier')
    expect(persona).toContain('or issue ask_user_question when user input is required')
  })

  it('keeps the persona to identity and principles, with mechanism rules in owned sections', async () => {
    const profile = await readRelative('../../profile/cordis.patch.yml')
    const persona = profile.slice(profile.indexOf('persona: >-'), profile.indexOf('# Keep the upstream sandbox'))
    expect(persona.split(/\s+/).length).toBeLessThan(260)
    for (const name of ['osnative:delegations', 'osnative:phone', 'osnative:user', 'osnative:authorization']) {
      expect(await readRelative('./prompt-sections.ts')).toContain(`'${name}'`)
    }
  })
})
