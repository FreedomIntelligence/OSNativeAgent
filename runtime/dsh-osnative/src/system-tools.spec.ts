import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'

const readRelative = async (path: string): Promise<string> => await readFile(
  fileURLToPath(new URL(path, import.meta.url)),
  'utf8',
)

describe('OS system Skill contract', () => {
  it('exposes editable alarm fields rather than an identity-only successful no-op', async () => {
    const contract = JSON.parse(await readRelative('../skills/os-system-tools/tool-contract.json'))
    const alarm = contract.groups.find((group: { schema_tool: string }) => group.schema_tool === 'get_alarm_tool_schema')
    const modify = alarm.tools.find((tool: { name: string }) => tool.name === 'modify_alarm')
    expect(modify.parameters).toMatchObject({
      required: ['entityId'], minProperties: 2, additionalProperties: false,
      properties: {
        alarmTime: { type: 'string' }, alarmTitle: { type: 'string' },
        alarmState: { enum: [0, 1] }, daysOfWakeType: { enum: [0, 1, 2, 3, 4] },
        daysOfWeek: { type: 'array' },
      },
    })
  })

  it('freezes the eight entries and twenty-four child tools under OS identity', async () => {
    const raw = await readRelative('../skills/os-system-tools/tool-contract.json')
    const contract = JSON.parse(raw) as {
      provider: string
      capability_prefix: string
      entry_tools: Array<{ name: string, parameters: Record<string, unknown> }>
      contract_version: string
      groups: Array<{ schema_tool: string, tools: Array<{ name: string, backend: string, parameters: Record<string, unknown> }> }>
    }

    expect(contract.provider).toBe('OS')
    expect(contract.contract_version).toBe('2.2.0')
    expect(contract.capability_prefix).toBe('os.device_tools')
    expect(raw).not.toMatch(/xiaoyi/i)
    expect(contract.entry_tools.map(entry => entry.name)).toEqual([
      'get_alarm_tool_schema',
      'get_calendar_tool_schema',
      'get_collection_tool_schema',
      'get_contact_tool_schema',
      'get_device_file_tool_schema',
      'get_note_tool_schema',
      'get_photo_tool_schema',
      'call_device_tool',
    ])
    expect(contract.groups.flatMap(group => group.tools).map(tool => tool.name)).toEqual([
      'create_alarm', 'search_alarm', 'modify_alarm', 'delete_alarm',
      'create_calendar_event', 'search_calendar_event', 'modify_calendar_event', 'delete_calendar_event',
      'add_collection', 'query_collection', 'delete_collection',
      'search_contact', 'call_phone', 'search_message', 'send_message',
      'search_file', 'upload_file', 'save_file_to_file_manager',
      'create_note', 'search_notes', 'modify_note',
      'search_photo', 'upload_photo', 'save_photo_to_gallery',
    ])

    const emptySchema = { type: 'object', properties: {}, required: [], additionalProperties: false }
    expect(contract.entry_tools.slice(0, 7).every(entry => JSON.stringify(entry.parameters) === JSON.stringify(emptySchema))).toBe(true)
    expect(contract.entry_tools[7]?.parameters).toMatchObject({
      type: 'object',
      required: ['toolName', 'arguments'],
      additionalProperties: false,
    })

    const calendar = contract.groups.find(group => group.schema_tool === 'get_calendar_tool_schema')!.tools
    expect(calendar).toHaveLength(4)
    expect(calendar.every(tool => tool.backend === 'ANDROID_APPFUNCTIONS')).toBe(true)
    expect(calendar[0]?.parameters).toMatchObject({
      required: ['title', 'start_time', 'end_time'],
      additionalProperties: false,
    })
    expect(calendar[1]?.parameters).toMatchObject({ required: [], additionalProperties: false })
    expect(calendar[2]?.parameters).toMatchObject({ required: ['event_id'], additionalProperties: false })
    expect(calendar[3]?.parameters).toMatchObject({ required: ['event_id'], additionalProperties: false })
  })

  it('keeps authority and real-data rules in the reviewed Skill', async () => {
    const skill = await readRelative('../skills/os-system-tools/SKILL.md')
    expect(skill).toContain('Android OS broker as the authority')
    expect(skill).not.toContain('os.device_tools.<entry-name>.v1')
    for (const entry of [
      'get_alarm_tool_schema',
      'get_calendar_tool_schema',
      'get_collection_tool_schema',
      'get_contact_tool_schema',
      'get_device_file_tool_schema',
      'get_note_tool_schema',
      'get_photo_tool_schema',
      'call_device_tool',
    ]) {
      expect(skill).toContain(`os.device_tools.${entry}.v1`)
    }
    expect(skill).toContain('Do not search for or synthesize an entry ID.')
    expect(skill).toContain('not a task-time prompt dependency')
    expect(skill).toContain('osa-artifact://')
    expect(skill).toContain('Do not substitute hard-coded samples, placeholder bytes, fake telemetry, or metadata-only photo saves.')
    expect(skill).toContain('trusted on-device confirmation')
  })
})
