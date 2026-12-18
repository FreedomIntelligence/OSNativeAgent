import { randomBytes, randomInt } from 'node:crypto'
import { spawn, spawnSync } from 'node:child_process'
import {
  createWriteStream,
  existsSync,
  lstatSync,
  mkdirSync,
  openSync,
  closeSync,
  realpathSync,
  symlinkSync,
  writeFileSync,
  readFileSync,
} from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const runtimeRoot = resolve(dirname(fileURLToPath(import.meta.url)))
const configuredStateRoot = process.env.DSH_HOME
const stateRoot = resolve(runtimeRoot, configuredStateRoot?.trim() ? configuredStateRoot : '.state')
const profileSource = join(runtimeRoot, 'profile')
const profileLink = join(stateRoot, 'profiles', 'osnative')
const secretPath = join(stateRoot, 'android.secret')
const logRoot = join(stateRoot, 'logs')

function required(name, fallbackName) {
  const value = process.env[name] ?? (fallbackName === undefined ? undefined : process.env[fallbackName])
  if (value === undefined || value.trim().length === 0) {
    throw new Error(`${name}${fallbackName === undefined ? '' : ` (or ${fallbackName})`} is required`)
  }
  return value.trim()
}

function openAIBaseURL(value) {
  const url = new URL(value)
  // Accept the convenient gateway origin users normally export. The selected
  // adapter uses the selected OpenAI-compatible v1 protocol.
  if (url.pathname === '' || url.pathname === '/') url.pathname = '/v1'
  return url.toString().replace(/\/$/u, '')
}

function ensureProfileLink() {
  mkdirSync(dirname(profileLink), { recursive: true, mode: 0o700 })
  try {
    const stat = lstatSync(profileLink)
    if (!stat.isSymbolicLink() || realpathSync(profileLink) !== realpathSync(profileSource)) {
      throw new Error(`${profileLink} already exists and is not this repository's profile`)
    }
  } catch (error) {
    if (error?.code !== 'ENOENT') throw error
    symlinkSync(profileSource, profileLink, 'dir')
  }
}

function persistentAndroidSecret() {
  mkdirSync(stateRoot, { recursive: true, mode: 0o700 })
  if (!existsSync(secretPath)) {
    const descriptor = openSync(secretPath, 'wx', 0o600)
    try {
      writeFileSync(descriptor, `${randomBytes(48).toString('base64url')}\n`)
    } finally {
      closeSync(descriptor)
    }
  }
  const value = readFileSync(secretPath, 'utf8').trim()
  if (value.length < 32 || /[\r\n]/u.test(value)) throw new Error(`${secretPath} is malformed`)
  return value
}

function buildPlugin() {
  // OSA_PLUGIN_BUILD: auto (default) keeps the desktop workflow unchanged —
  // build from source whenever tsc is installed. Prebuilt tarballs for the
  // on-device mode ship dsh-osnative/lib without the TypeScript toolchain; set
  // OSA_PLUGIN_BUILD=never to always skip the compiler.
  const mode = process.env.OSA_PLUGIN_BUILD ?? 'auto'
  if (mode !== 'auto' && mode !== 'never') throw new Error('OSA_PLUGIN_BUILD must be auto or never')
  const prebuilt = existsSync(join(runtimeRoot, 'dsh-osnative', 'lib', 'index.js'))
  if (mode === 'never') {
    if (!prebuilt) throw new Error('OSA_PLUGIN_BUILD=never requires a prebuilt dsh-osnative/lib')
    process.stdout.write('Using the prebuilt dsh-osnative plugin (OSA_PLUGIN_BUILD=never).\n')
    return
  }
  const tsc = join(runtimeRoot, 'node_modules', '.bin', process.platform === 'win32' ? 'tsc.cmd' : 'tsc')
  if (!existsSync(tsc)) {
    if (prebuilt) {
      process.stdout.write('tsc is not installed; using the prebuilt dsh-osnative plugin.\n')
      return
    }
    throw new Error('tsc is not installed and dsh-osnative/lib is missing; install dependencies first')
  }
  const result = spawnSync(tsc, ['-b', 'dsh-osnative/tsconfig.json', '--pretty', 'false'], {
    cwd: runtimeRoot,
    stdio: 'inherit',
  })
  if (result.status !== 0) throw new Error('OS-native DeepSeekHarness plugin build failed')
}

async function main() {
  const linkPort = Number(process.env.OSA_LINK_PORT ?? 37437)
  const clientPort = Number(process.env.OSA_CLIENT_PORT ?? 37438)
  if (![linkPort, clientPort].every(port => Number.isInteger(port) && port >= 1024 && port <= 65535) || linkPort === clientPort) {
    throw new Error('OSA_LINK_PORT / OSA_CLIENT_PORT must be distinct ports in 1024..65535')
  }
  const androidSerial = required('OSA_ANDROID_SERIAL', 'ADB_SERIAL')
  if (!/^[A-Za-z0-9._:-]+$/u.test(androidSerial)) throw new Error('invalid Android serial')
  const modelApiKey = required('OSA_MODEL_API_KEY', 'OPENAI_API_KEY')
  const modelBaseUrl = openAIBaseURL(required('OSA_MODEL_BASE_URL', 'OPENAI_BASE_URL'))
  const modelId = process.env.OSA_MODEL_ID ?? process.env.OPENAI_MODEL ?? 'gpt-5.4'
  const modelApi = process.env.OSA_MODEL_API ?? 'openai-completions'
  if (!['openai-completions', 'openai-responses'].includes(modelApi)) {
    throw new Error('OSA_MODEL_API must be openai-completions or openai-responses')
  }
  buildPlugin()
  const { observationMode } = await import('./dsh-osnative/lib/observation-mode.js')
  const mode = observationMode()
  const modelInput = mode === 'text' ? 'text' : 'text,image'
  ensureProfileLink()
  const androidSecret = persistentAndroidSecret()
  const pairingCode = String(randomInt(0, 100_000_000)).padStart(8, '0')
  mkdirSync(logRoot, { recursive: true, mode: 0o700 })
  const stdoutLog = createWriteStream(join(logRoot, 'runtime.log'), { flags: 'a', mode: 0o600 })
  const stderrLog = createWriteStream(join(logRoot, 'runtime.error.log'), { flags: 'a', mode: 0o600 })
  const dshBin = resolve(dirname(fileURLToPath(import.meta.resolve('@deepseek-ai/dsh/package.json'))), 'lib', 'bin.js')
  const tlsClockArgs = process.env.OSA_RUNTIME_MODE === 'ondevice' && modelBaseUrl.startsWith('https:')
    ? ['--import', join(runtimeRoot, 'ondevice', 'tls-clock.mjs')]
    : []

  process.stdout.write(`OS-native runtime state: ${stateRoot}\n`)
  process.stdout.write(`OS-native observation mode: ${mode}\n`)
  process.stdout.write(`Android pairing code: ${pairingCode}\n`)
  process.stdout.write(`Waiting for the Android OS-native Agent at port ${linkPort}; control port ${clientPort}.\n`)

  const childEnv = {
    ...process.env,
    DSH_HOME: stateRoot,
    DSH_TELEMETRY_DISABLED: '1',
    DSH_PERMISSION_MODE: 'read-only',
    OSA_ANDROID_SECRET: androidSecret,
    OSA_PAIRING_CODE: pairingCode,
    OSA_MODEL_API_KEY: modelApiKey,
    OSA_MODEL_BASE_URL: modelBaseUrl,
    OSA_MODEL_ID: modelId,
    OSA_MODEL_API: modelApi,
    OSA_MODEL_INPUT: modelInput,
    OSA_OBSERVATION_MODE: mode,
    OSA_ANDROID_SERIAL: androidSerial,
    OSA_MODEL_PROVIDER: 'osnative-model',
    NODE_OPTIONS: '',
  }
  let child
  let stopping = false
  let restartTimer
  let unexpectedRestarts = 0
  let childStartedAt = 0
  const scheduleLaunch = delayMs => {
    restartTimer = setTimeout(() => {
      restartTimer = undefined
      if (!stopping) launch()
    }, delayMs)
  }
  const launch = () => {
    childStartedAt = Date.now()
    child = spawn(process.execPath, [...tlsClockArgs, '--expose-internals', dshBin, '--profile', 'osnative'], {
      cwd: runtimeRoot,
      env: childEnv,
      stdio: ['ignore', 'pipe', 'pipe'],
    })
    child.stdout.on('data', chunk => {
      process.stdout.write(chunk)
      stdoutLog.write(chunk)
    })
    child.stderr.on('data', chunk => {
      process.stderr.write(chunk)
      stderrLog.write(chunk)
    })
    child.once('exit', (code, signal) => {
      if (!stopping && code === 75) {
        process.stdout.write('Restarting the computer-side Agent loop after an evaluator fault.\n')
        scheduleLaunch(500)
        return
      }
      if (!stopping && (code !== 0 || signal !== null)) {
        if (Date.now() - childStartedAt >= 60_000) unexpectedRestarts = 0
        unexpectedRestarts += 1
        if (unexpectedRestarts <= 3) {
          const delayMs = Math.min(5_000, 500 * (2 ** (unexpectedRestarts - 1)))
          const reason = signal === null ? `exit ${code ?? 1}` : `signal ${signal}`
          process.stderr.write(
            `Computer-side Agent stopped unexpectedly (${reason}); restart ${unexpectedRestarts}/3 in ${delayMs}ms.\n`,
          )
          scheduleLaunch(delayMs)
          return
        }
        process.stderr.write('Computer-side Agent restart budget exhausted.\n')
      }
      stdoutLog.end()
      stderrLog.end()
      process.exitCode = stopping ? 0 : code ?? 1
    })
  }
  const stop = signal => {
    stopping = true
    if (restartTimer !== undefined) clearTimeout(restartTimer)
    if (child !== undefined && !child.killed) child.kill(signal)
  }
  process.once('SIGINT', () => stop('SIGINT'))
  process.once('SIGTERM', () => stop('SIGTERM'))
  launch()
}

try {
  await main()
} catch (error) {
  process.stderr.write(`OS-native runtime failed to start: ${error instanceof Error ? error.message : String(error)}\n`)
  process.exitCode = 1
}
