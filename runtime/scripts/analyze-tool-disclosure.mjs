import { readFileSync } from 'node:fs'
import { basename, join, resolve } from 'node:path'

const directories = process.argv.slice(2).map(value => resolve(value))
if (directories.length === 0) {
  process.stderr.write('Usage: node runtime/scripts/analyze-tool-disclosure.mjs RUN_DIR [...]\n')
  process.exitCode = 2
} else {
  const runs = directories.map(analyzeRun)
  process.stdout.write(`${JSON.stringify({
    format: 'osnative-tool-disclosure-analysis-v1',
    run_count: runs.length,
    runs,
  }, null, 2)}\n`)
}

function analyzeRun(directory) {
  const model = readJsonl(join(directory, 'model.jsonl'))
  const tools = readJsonl(join(directory, 'tools.jsonl'))
  let previous = new Set()
  const headers = model
    .filter(row => row.event_type === 'request/header')
    .map(row => {
      const definitions = row.data?.header?.tools
      const names = Array.isArray(definitions)
        ? definitions.map(value => value?.name).filter(value => typeof value === 'string')
        : []
      const appNames = names.filter(name => name.startsWith('app_'))
      const current = new Set(appNames)
      const result = {
        event_seq: row.event_seq,
        reason: row.data?.reason ?? null,
        total_tools: names.length,
        app_tools: appNames.length,
        added_app_tools: [...current].filter(name => !previous.has(name)).sort(),
        removed_app_tools: [...previous].filter(name => !current.has(name)).sort(),
      }
      previous = current
      return result
    })
  const calls = tools
    .filter(row => row.event_type === 'tool/call')
    .map(row => ({
      event_seq: row.event_seq,
      name: row.data?.name,
      arguments: parseArguments(row.data?.arguments),
    }))
  const appCalls = calls.filter(row => typeof row.name === 'string' && row.name.startsWith('app_'))
  const visibilityFailures = []
  for (const call of appCalls) {
    const header = [...headers].reverse().find(value => value.event_seq < call.event_seq)
    if (header === undefined) {
      visibilityFailures.push({ event_seq: call.event_seq, name: call.name, reason: 'no_prior_header' })
      continue
    }
    const visible = visibleAppsAt(model, header.event_seq)
    if (!visible.has(call.name)) {
      visibilityFailures.push({ event_seq: call.event_seq, name: call.name, reason: 'not_visible' })
    }
  }
  return {
    session_id: basename(directory),
    directory,
    headers,
    skill_calls: calls.filter(row => row.name === 'skill').map(row => row.arguments?.name ?? null),
    app_calls: appCalls.map(row => row.name),
    broker_calls: calls.filter(row => row.name === 'os_search_tools' || row.name === 'os_call').map(row => row.name),
    invariants: {
      has_request_header: headers.length > 0,
      initial_app_tools_zero: headers[0]?.app_tools === 0,
      every_app_call_was_visible: visibilityFailures.length === 0,
      app_visibility_failures: visibilityFailures,
    },
  }
}

function visibleAppsAt(model, headerSeq) {
  const row = model.find(value => value.event_type === 'request/header' && value.event_seq === headerSeq)
  const definitions = row?.data?.header?.tools
  return new Set(Array.isArray(definitions)
    ? definitions.map(value => value?.name).filter(value => typeof value === 'string' && value.startsWith('app_'))
    : [])
}

function parseArguments(value) {
  if (typeof value !== 'string') return null
  try {
    const parsed = JSON.parse(value)
    return typeof parsed === 'object' && parsed !== null && !Array.isArray(parsed) ? parsed : null
  } catch {
    return null
  }
}

function readJsonl(path) {
  try {
    return readFileSync(path, 'utf8').split('\n').filter(Boolean).map(line => JSON.parse(line))
  } catch (error) {
    throw new Error(`cannot read ${path}: ${error instanceof Error ? error.message : String(error)}`)
  }
}
