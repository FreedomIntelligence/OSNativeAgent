import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import tls from 'node:tls'

const root = resolve(process.argv[2] ?? 'ondevice')
const native = createRequire(import.meta.url)(join(root, 'tls-clock.node'))
const directory = mkdtempSync(join(tmpdir(), 'osa-tls-clock-'))
const clockNow = Date.now()
const bootNow = native.boottime()
const key = join(directory, 'key.pem'), cert = join(directory, 'cert.pem')
let server
try {
  const result = spawnSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes',
    '-keyout', key, '-out', cert, '-days', '2', '-subj', '/CN=localhost',
    '-addext', 'subjectAltName=DNS:localhost'], { encoding: 'utf8' })
  assert.equal(result.status, 0, result.stderr)
  server = tls.createServer({ key: readFileSync(key), cert: readFileSync(cert) }, socket => socket.end())
  server.on('tlsClientError', () => {})
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const original = tls.createSecureContext
  tls.createSecureContext = function (...args) {
    const context = Reflect.apply(original, this, args)
    native.install(context.context._external)
    return context
  }
  const connect = (options = {}) => new Promise(resolve => {
    const socket = tls.connect({ host: '127.0.0.1', port: server.address().port,
      servername: 'localhost', ca: readFileSync(cert), rejectUnauthorized: true, ...options }, () => {
      resolve(socket.authorized ? 'verified' : socket.authorizationError); socket.destroy()
    })
    socket.on('error', error => resolve(error.code))
  })
  native.configure(clockNow, bootNow)
  assert.equal(await connect(), 'verified')
  assert.equal(await connect({ servername: 'wrong.example' }), 'ERR_TLS_CERT_ALTNAME_INVALID')
  assert.equal(await connect({ ca: [] }), 'DEPTH_ZERO_SELF_SIGNED_CERT')
  native.configure(clockNow + 366 * 86400000, bootNow)
  assert.equal(await connect(), 'CERT_HAS_EXPIRED')
  native.configure(clockNow - 86400000, bootNow)
  assert.equal(await connect(), 'CERT_NOT_YET_VALID')
  if (bootNow >= 8 * 86400000) {
    native.configure(clockNow, bootNow - 8 * 86400000)
    assert.notEqual(await connect(), 'verified')
  } else {
    assert.throws(() => native.configure(clockNow, -1), /invalid TLS clock/)
  }
  native.configure(clockNow, bootNow + 86400000)
  assert.notEqual(await connect(), 'verified')
  native.configure(clockNow, bootNow)
  const dateNow = Date.now
  Date.now = () => clockNow + 366 * 86400000
  try { assert.equal(await connect(), 'verified') } finally { Date.now = dateNow }
  const anchor = { boot_id: readFileSync('/proc/sys/kernel/random/boot_id', 'utf8').trim(),
    epoch_ms: clockNow, boottime_ms: bootNow }
  const bootstrap = (values = anchor, env = {}) => {
    writeFileSync(join(directory, 'tls-clock.json'), JSON.stringify(values))
    return spawnSync(process.execPath, ['--import', join(root, 'tls-clock.mjs'), '-e',
      'console.log(process.env.OSA_TLS_CLOCK_ACTIVE)'], {
      env: { ...process.env, DSH_HOME: directory, ...env }, encoding: 'utf8' })
  }
  assert.equal(bootstrap().status, 0)
  assert.notEqual(bootstrap({ ...anchor, boot_id: 'another-boot' }).status, 0)
  assert.notEqual(bootstrap({ ...anchor, boottime_ms: bootNow - 8 * 86400000 }).status, 0)
  assert.notEqual(bootstrap({ ...anchor, boottime_ms: bootNow + 86400000 }).status, 0)
  assert.notEqual(bootstrap(anchor, { NODE_TLS_REJECT_UNAUTHORIZED: '0' }).status, 0)
  console.log(JSON.stringify({ verified: true, model_calls: 0,
    cases: ['trusted_certificate', 'hostname_rejected', 'untrusted_rejected', 'expired_rejected',
      'not_yet_valid_rejected', 'stale_anchor_rejected', 'future_anchor_rejected',
      'js_wall_clock_independent', 'bootstrap', 'boot_mismatch_rejected', 'tls_bypass_rejected'] }))
} finally {
  if (server) await new Promise(resolve => server.close(resolve))
  rmSync(directory, { recursive: true, force: true })
}
