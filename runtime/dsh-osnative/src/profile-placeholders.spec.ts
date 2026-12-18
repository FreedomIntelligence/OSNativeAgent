import { describe, expect, it } from 'vitest'
import { maskProfileValues, profileFieldsIn, substituteProfile } from './profile-placeholders.js'

const values = { passport_number: 'E12341204', email_address: 'jordan.lee@example.test', full_name: 'Jordan "J" Lee' }

describe('profile placeholders in App call arguments', () => {
  it('finds fields in plain strings and inside JSON-encoded arguments', () => {
    const args = {
      request_json: JSON.stringify({ travelers: [{ name: '{profile:full_name}', document_number: '{profile:passport_number}' }],
        contact_email: '{profile:email_address}' }),
      note: 'send to {profile:email_address}',
    }
    expect(profileFieldsIn(args)).toEqual(['email_address', 'full_name', 'passport_number'])
  })

  it('substitutes values and keeps an embedded JSON argument valid even with quotes', () => {
    const args = { request_json: JSON.stringify({ travelers: [{ name: '{profile:full_name}', document_number: '{profile:passport_number}' }] }),
      note: 'hi {profile:email_address}', other: 3 }
    const out = substituteProfile(args, values) as { request_json: string, note: string, other: number }
    expect(JSON.parse(out.request_json)).toEqual({ travelers: [{ name: 'Jordan "J" Lee', document_number: 'E12341204' }] })
    expect(out.note).toBe('hi jordan.lee@example.test')
    expect(out.other).toBe(3)
  })

  it('leaves unknown placeholders and ordinary text unchanged', () => {
    expect(substituteProfile({ a: '{profile:unknown_field}', b: 'no placeholder' }, values))
      .toEqual({ a: '{profile:unknown_field}', b: 'no placeholder' })
  })

  it('masks values an App echoes back before the model sees them', () => {
    const result = { status: 'success', data: { result_json: ['{"document":"E12341204","contact":"jordan.lee@example.test"}'], suffix: '1204' } }
    const masked = JSON.stringify(maskProfileValues(result, values))
    expect(masked).not.toContain('E12341204')
    expect(masked).not.toContain('jordan.lee@example.test')
    expect(masked).toContain('[profile:passport_number]')
    expect(masked).toContain('1204')
  })
})
