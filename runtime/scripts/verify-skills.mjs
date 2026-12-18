import { access, readFile, readdir } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { execFileSync } from 'node:child_process'
import { dirname, join } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { Context } from '@deepseek-ai/cordis'
import { ToolRuntime, validateJsonSchemaValue } from '@deepseek-ai/dsh-tools'
import { OsTools } from '../dsh-osnative/lib/tools.js'
import { assertRuntimeToolsAvailable, parseRuntimeToolContract } from '../dsh-osnative/lib/runtime-tool-contract.js'

const appfunctionsOnly = process.argv.includes('--appfunctions-only')
const runtimeRoot = dirname(dirname(fileURLToPath(import.meta.url)))
const skillRoot = join(runtimeRoot, 'dsh-osnative', 'skills')
const expectedUniqueAppFunctions = 79
const expectedAppFunctionCounts = new Map([
  ['email', 12],
  ['flight-travel', 24],
  ['hotel-subscriptions', 10],
  ['shopping-alerts', 6],
  ['health-manager', 8],
  ['smart-home', 6],
  ['map-navigation', 7],
  ['ride-hailing', 13],
])
// Discover every packaged Skill, including procedural Skills with no tool
// contract. Adding a Skill must not require another hand-maintained file list.
const expectedNames = []
for (const entry of await readdir(skillRoot, { withFileTypes: true })) {
  if (!entry.isDirectory()) continue
  await access(join(skillRoot, entry.name, 'SKILL.md'))
  expectedNames.push(entry.name)
}
expectedNames.sort()
const expectedSystemEntries = [
  'get_alarm_tool_schema',
  'get_calendar_tool_schema',
  'get_collection_tool_schema',
  'get_contact_tool_schema',
  'get_device_file_tool_schema',
  'get_note_tool_schema',
  'get_photo_tool_schema',
  'call_device_tool',
]
const expectedSystemSubtools = [
  'create_alarm', 'search_alarm', 'modify_alarm', 'delete_alarm',
  'create_calendar_event', 'search_calendar_event', 'modify_calendar_event', 'delete_calendar_event',
  'add_collection', 'query_collection', 'delete_collection',
  'search_contact', 'call_phone', 'search_message', 'send_message',
  'search_file', 'upload_file', 'save_file_to_file_manager',
  'create_note', 'search_notes', 'modify_note',
  'search_photo', 'upload_photo', 'save_photo_to_gallery',
]

const rootRequire = createRequire(import.meta.url)
const dshRequire = createRequire(rootRequire.resolve('@deepseek-ai/dsh/package.json'))
const skillModule = await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill')))
const filesystemModule = await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill-filesystem')))

const ctx = new Context()
const registryFiber = ctx.plugin(skillModule.default)
await registryFiber
filesystemModule.apply.inject = filesystemModule.inject
const providerFiber = ctx.plugin(filesystemModule.apply, {
  includeDefaultRoots: false,
  customSkillDirs: [skillRoot],
  watch: false,
})
await providerFiber

// Register the production control tools and inspect the actual schema surface.
// No device, model, or broker invocation is needed for contract verification.
const coreCtx = new Context()
coreCtx.provide('systemPrompt', { tools: () => {} })
new ToolRuntime(coreCtx)
new OsTools(coreCtx, {})

try {
  const summaries = await ctx.skills.list({ cwd: runtimeRoot })
  const actualNames = summaries.map(skill => skill.name).sort()
  if (JSON.stringify(actualNames) !== JSON.stringify(expectedNames)) {
    throw new Error(`DSH discovered ${JSON.stringify(actualNames)}, expected ${JSON.stringify(expectedNames)}`)
  }
  for (const name of [...expectedAppFunctionCounts.keys(), 'os-system-tools']) {
    if (!actualNames.includes(name)) throw new Error(`Required executable Skill is missing: ${name}`)
  }

  const uniqueFunctions = new Set()
  let checkedRuntimeTools = 0
  for (const summary of summaries) {
    const definition = await ctx.skills.get(summary.name, { cwd: runtimeRoot })
    if (definition === undefined || definition.content.trim().length === 0) {
      throw new Error(`DSH could not load ${summary.name}`)
    }
    const appContract = definition.metadata?.osnative?.['appfunction-contract']
    const osContract = definition.metadata?.['osnative-contract']
    const runtimeContract = definition.metadata?.osnative?.['runtime-tool-contract']
    const contractPath = join(skillRoot, summary.name, 'tool-contract.json')
    if (appContract === undefined && osContract === undefined && runtimeContract === undefined) {
      if (expectedAppFunctionCounts.has(summary.name) || summary.name === 'os-system-tools') {
        throw new Error(`${summary.name} lost its executable contract declaration`)
      }
      if (await access(contractPath).then(() => true, () => false)) {
        throw new Error(`${summary.name} has an undeclared tool-contract.json`)
      }
      continue
    }
    const contract = JSON.parse(await readFile(contractPath, 'utf8'))
    if (runtimeContract !== undefined) {
      if (runtimeContract !== 'tool-contract.json' || appContract !== undefined || osContract !== undefined) {
        throw new Error(`${summary.name} has an invalid or ambiguous runtime contract declaration`)
      }
      const parsed = parseRuntimeToolContract(contract)
      assertRuntimeToolsAvailable(parsed, name => coreCtx.tools.get(name))
      const documented = new Set(Array.from(definition.content.matchAll(/`([a-z][a-z0-9_]*)(?:\([^`\n]*\))?`/gu), match => match[1]))
      for (const tool of parsed.tools) {
        if (!documented.has(tool.name)) {
          throw new Error(`${summary.name} does not explain required tool ${tool.name}`)
        }
      }
      if (summary.name === 'event-monitoring') verifyMonitorExamples(await readFile(join(skillRoot, summary.name, 'references/monitor-contract-guide.md'), 'utf8'), contract)
      if (summary.name === 'task-management') {
        const examples = [...definition.content.matchAll(/```json\s*\n([\s\S]*?)\n```/gu)]
        if (examples.length === 0) throw new Error('task-management has no invocation example')
        for (const example of examples) {
          const args = JSON.parse(example[1])
          const tool = Object.hasOwn(args, 'task_ids') ? 'os_wait_for_event' : 'os_task_update'
          const errors = validateJsonSchemaValue(coreCtx.tools.get(tool).parameters, args)
          if (errors.length > 0) throw new Error(`Invalid ${tool} example: ` + errors.join('; '))
        }
      }
      checkedRuntimeTools += parsed.tools.length
      continue
    }
    if (summary.name === 'os-system-tools') {
      if (appfunctionsOnly) continue
      verifySystemContract(contract)
      verifySystemSkillRouting(definition.content, contract)
      await verifySystemParametersAgainstSource(contract)
      continue
    }
    const expectedCount = expectedAppFunctionCounts.get(summary.name)
    if (definition.metadata?.osnative?.['appfunction-contract'] !== 'tool-contract.json') {
      throw new Error(`${summary.name} does not declare its progressive-disclosure contract`)
    }
    if (expectedCount === undefined || !Array.isArray(contract.tools) || contract.tools.length !== expectedCount) {
      throw new Error(`${summary.name} has ${contract.tools?.length ?? 'invalid'} tools, expected ${expectedCount ?? 'a registered count'}`)
    }
    for (const tool of contract.tools) {
      uniqueFunctions.add(`${tool.package}/${tool.function_id}`)
    }
  }
  if (uniqueFunctions.size !== expectedUniqueAppFunctions) {
    throw new Error(`Skill contracts reference ${uniqueFunctions.size} unique AppFunctions, expected ${expectedUniqueAppFunctions}`)
  }
  process.stdout.write(`PASS: DSH discovered and loaded ${actualNames.join(', ')}; ${uniqueFunctions.size} unique third-party AppFunctions; ${checkedRuntimeTools} runtime tools match their Skill schemas; ${appfunctionsOnly ? 'OS contract checks skipped (--appfunctions-only)' : '8 OS entries and 24 OS subtools'}\n`)
} finally {
  await providerFiber.dispose()
  await registryFiber.dispose()
}

function verifyMonitorExamples(content, contract) {
  const schema = coreCtx.tools.get('os_monitor_register').parameters
  const sources = contract.event_sources?.map(row => row.source).sort()
  if (JSON.stringify(sources) !== JSON.stringify([...schema.properties.source.enum].sort())) {
    throw new Error('event-monitoring source inventory differs from the executable schema')
  }
  const examples = [...content.matchAll(/```json\s*\n([\s\S]*?)\n```/gu)]
  if (examples.length === 0) throw new Error('event-monitoring has no JSON invocation examples')
  for (const example of examples) {
    const errors = validateJsonSchemaValue(schema, JSON.parse(example[1]))
    if (errors.length > 0) throw new Error(`Invalid monitor invocation example: ${errors.join('; ')}`)
  }
}

function verifySystemSkillRouting(content, contract) {
  if (content.includes('os.device_tools.<entry-name>.v1')) {
    throw new Error('os-system-tools must not leave the model an entry-id template to infer')
  }
  for (const entry of contract.entry_tools ?? []) {
    const capabilityId = `${contract.capability_prefix}.${entry.name}.v1`
    if (!content.includes(`\`${entry.name}\``) || !content.includes(`\`${capabilityId}\``)) {
      throw new Error(`os-system-tools does not publish the exact direct/fallback route for ${entry.name}`)
    }
  }
}

function verifySystemContract(contract) {
  if (contract.provider !== 'OS' || contract.capability_prefix !== 'os.device_tools') {
    throw new Error('os-system-tools must use the OS provider and os.device_tools capability prefix')
  }
  if (/xiaoyi/i.test(JSON.stringify(contract))) {
    throw new Error('os-system-tools executable contract contains a Xiaoyi namespace')
  }
  const entries = contract.entry_tools
  if (!Array.isArray(entries) || JSON.stringify(entries.map(entry => entry.name)) !== JSON.stringify(expectedSystemEntries)) {
    throw new Error('os-system-tools entry names or order drifted from the frozen eight-entry contract')
  }
  const emptySchema = { type: 'object', properties: {}, required: [], additionalProperties: false }
  for (const entry of entries.slice(0, 7)) {
    if (JSON.stringify(entry.parameters) !== JSON.stringify(emptySchema)) {
      throw new Error(`${entry.name} no longer has the frozen empty input schema`)
    }
  }
  const call = entries[7]
  if (JSON.stringify(call.parameters.required) !== JSON.stringify(['toolName', 'arguments'])
      || call.parameters.additionalProperties !== false
      || call.parameters.properties?.toolName?.type !== 'string'
      || call.parameters.properties?.arguments?.type !== 'object') {
    throw new Error('call_device_tool input schema drifted')
  }
  if (!Array.isArray(contract.groups) || contract.groups.length !== 7) {
    throw new Error('os-system-tools must contain seven schema groups')
  }
  const subtools = contract.groups.flatMap(group => group.tools ?? [])
  if (JSON.stringify(subtools.map(tool => tool.name)) !== JSON.stringify(expectedSystemSubtools)) {
    throw new Error('os-system-tools subtool names or order drifted from the frozen 24-tool contract')
  }
  for (const tool of subtools) {
    if (tool.parameters?.type !== 'object' || typeof tool.description !== 'string'
        || typeof tool.side_effect !== 'string' || typeof tool.backend !== 'string') {
      throw new Error(`${tool.name} has an incomplete machine contract`)
    }
  }
}

async function verifySystemParametersAgainstSource(contract) {
  // Prefer the locally compiled APK used by source-checkout installation.
  // Private reference workspaces may still retain a prebuilt artifact.
  const localApk = join(runtimeRoot, '..', 'apps', 'osagent', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk')
  const apk = await access(localApk).then(() => localApk, () => join(runtimeRoot, '..', 'apks', 'osagent.apk'))
  const packaged = JSON.parse(execFileSync('unzip', ['-p', apk, 'assets/tool-contract.json'], {
    encoding: 'utf8', timeout: 10000, maxBuffer: 1024 * 1024,
  }))
  if (JSON.stringify(contract) !== JSON.stringify(packaged)) {
    throw new Error('OS tool contract differs from the local Agent APK')
  }
}
