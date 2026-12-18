// Parse the shipped YAML with the installed loader dialect, evaluate expressions,
// and validate the provider using its real schema. No phone or model calls.
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath, pathToFileURL } from 'node:url'

const runtimeRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const require = createRequire(resolve(process.argv[2] ?? runtimeRoot, 'package.json'))
const baseRequire = createRequire(require.resolve('@deepseek-ai/dsh-base'))
const cordisRequire = createRequire(require.resolve('@deepseek-ai/cordis'))
const includePath = cordisRequire.resolve('@deepseek-ai/cordis-plugin-include')
const includeRequire = createRequire(includePath)
const { entryListSchema } = await import(pathToFileURL(includePath))
const { interpolate } = await import(pathToFileURL(includeRequire.resolve('@deepseek-ai/cordis-plugin-loader')))
const { Config } = await import(pathToFileURL(baseRequire.resolve('@deepseek-ai/dsh-llm-pi-ai')))
const { modelRetrySettings } = await import(pathToFileURL(resolve(runtimeRoot, 'dsh-osnative/lib/model-recovery.js')))
const yaml = includeRequire('js-yaml')
const patches = yaml.load(readFileSync(resolve(runtimeRoot, 'profile/cordis.patch.yml'), 'utf8'), { schema: entryListSchema })
assert.equal(patches.find(entry => entry.id === 'tool-result-pruner')?.disabled, true,
  'OS tool JSON, including current GUI recovery, must not pass through head/tail text slicing')
const raw = patches.find(entry => entry.id === 'llm-pi-ai').config
assert.equal(typeof raw.providers['osnative-model'].models[0].input.__jsExpr, 'string')
for (const [env, expected] of [
  [{}, ['text', 'image']],
  [{ OSA_OBSERVATION_MODE: 'text', OSA_MODEL_INPUT: 'text' }, ['text']],
  [{ OSA_OBSERVATION_MODE: 'hybrid', OSA_MODEL_INPUT: 'text,image' }, ['text', 'image']],
  [{ OSA_MODEL_INPUT: 'text' }, ['text']],
]) {
  const resolved = interpolate({ process: { env } }, raw)
  assert.deepEqual(resolved.providers['osnative-model'].models[0].input, expected)
  assert.deepEqual(resolved.providers['osnative-model'].requestTimeoutsMs, [120000, ...Array(10).fill(150000)])
  assert.equal(resolved.providers['osnative-model'].retryPolicy.maxRetries, 10)
  Config(resolved)
}
for (const env of [
  { OSA_MODEL_MAX_RETRIES: '20', OSA_MODEL_FIRST_REQUEST_TIMEOUT_S: '150', OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: '180', OSA_MODEL_RECOVERY_WAIT_S: '300' },
  { OSA_MODEL_MAX_RETRIES: '0' },
]) {
  const expected = modelRetrySettings(env)
  const resolved = interpolate({ process: { env } }, raw)
  const profile = resolved.providers['osnative-model']
  assert.deepEqual(profile.requestTimeoutsMs, [expected.first_request_timeout_s * 1000,
    ...Array(expected.max_retries).fill(expected.retry_request_timeout_s * 1000)])
  assert.equal(profile.retryPolicy.maxRetries, expected.max_retries)
  Config(resolved)
}
for (const env of [{ OSA_MODEL_MAX_RETRIES: '101' }, { OSA_MODEL_FIRST_REQUEST_TIMEOUT_S: '0' },
  { OSA_MODEL_RETRY_REQUEST_TIMEOUT_S: '601' }]) {
  assert.throws(() => interpolate({ process: { env } }, raw))
}
console.log('PASS: real profile loader/schema accept default/text/hybrid/legacy inputs and configurable retry limits')
