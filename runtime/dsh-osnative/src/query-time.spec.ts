import { describe, expect, it, vi, afterEach } from 'vitest'
import { queryMessage } from './sessions.js'

afterEach(() => vi.useRealTimers())

describe('original Android request date', () => {
  it('preserves submission date and timezone when a request is processed days later', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-10-18T08:00:00Z'))
    const message = queryMessage('query-delayed', '明天上午提醒我出门', '2026-10-15T15:59:00Z', 'Asia/Shanghai')
    expect(message.source).toMatchObject({ submittedAtDevice: '2026-10-15T15:59:00Z', timezoneAtSubmission: 'Asia/Shanghai' })
    expect(message.content.at(-1)).toEqual({ type: 'text', text: '明天上午提醒我出门' })
    expect(JSON.stringify(message)).not.toContain('2026-10-18')
    expect(JSON.parse(JSON.stringify(message)).source.submittedAtDevice).toBe('2026-10-15T15:59:00Z')
  })

  it('does not replace absent or malformed phone timestamps with host time', () => {
    for (const missing of [undefined, 'yesterday', '2026-10-15T23:59:00']) {
      const message = queryMessage('legacy-query', '明天提醒我', missing)
      expect(message.source).not.toHaveProperty('submittedAtDevice')
      expect(message.content).toEqual([{ type: 'text', text: '明天提醒我' }])
    }
  })
})
