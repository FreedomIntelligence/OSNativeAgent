import { expect, it } from 'vitest'
import { parseDateTime } from './datetime.js'

it('converts explicit Shanghai calendar time across a UTC date boundary', () => {
  expect(parseDateTime('2027-07-11T01:30:00+08:00')).toEqual({
    epoch_ms: Date.UTC(2027, 6, 10, 17, 30), iso_datetime: '2027-07-11T01:30:00.000+08:00', utc_datetime: '2027-07-10T17:30:00.000Z',
  })
  expect(parseDateTime('2028-02-29T10:30:00-05:00').epoch_ms).toBe(Date.UTC(2028, 1, 29, 15, 30))
})

it.each(['2027-02-29T10:30:00+08:00', '2027-07-11T25:30:00Z', 'tomorrow 14:00',
  '2027-07-11T14:00:00', '2027-07-11T14:00:00+08:60'])('rejects ambiguous or invalid date %s', value => {
  expect(() => parseDateTime(value)).toThrow()
})
