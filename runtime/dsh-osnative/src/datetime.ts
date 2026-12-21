/** Parse an explicit offset without guessing the owner's date or local zone. */
export function parseDateTime(value: string): { epoch_ms: number; iso_datetime: string; utc_datetime: string } {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.(\d{1,3}))?(Z|[+-]\d{2}:\d{2})$/u.exec(value)
  if (match === null) throw new Error('Use YYYY-MM-DDTHH:mm:ss[.SSS]Z or an explicit ±HH:mm offset; resolve relative dates from the current phone clock first')
  const [, year, month, day, hour, minute, second, fraction, zone] = match
  const parts = [year, month, day, hour, minute, second].map(Number)
  const [y, m, d, h, min, s] = parts as [number, number, number, number, number, number]
  const leap = y % 4 === 0 && (y % 100 !== 0 || y % 400 === 0)
  const days = [31, leap ? 29 : 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31]
  if (m < 1 || m > 12 || d < 1 || d > days[m - 1]! || h > 23 || min > 59 || s > 59) throw new Error('Invalid calendar date or time')
  if (zone !== 'Z' && (Number(zone!.slice(1, 3)) > 23 || Number(zone!.slice(4)) > 59)) throw new Error('Invalid UTC offset')
  const canonical = `${year}-${month}-${day}T${hour}:${minute}:${second}.${(fraction ?? '').padEnd(3, '0')}${zone}`
  const epoch = Date.parse(canonical)
  if (!Number.isSafeInteger(epoch)) throw new Error('Datetime is outside the supported range')
  return { epoch_ms: epoch, iso_datetime: canonical, utc_datetime: new Date(epoch).toISOString() }
}
