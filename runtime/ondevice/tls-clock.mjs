import { readFileSync } from 'node:fs'
import { createRequire, syncBuiltinESMExports } from 'node:module'
import { join } from 'node:path'
import tls from 'node:tls'

// Provisioned over ADB from the evaluator's real clock, bound to this boot.
// No network time service, proxy, Date override, or relaxed TLS validation.
const anchor = JSON.parse(readFileSync(join(process.env.DSH_HOME, 'tls-clock.json'), 'utf8'))
const bootId = readFileSync('/proc/sys/kernel/random/boot_id', 'utf8').trim()
const native = createRequire(import.meta.url)('./tls-clock.node')
// proot-distro substitutes /proc/uptime; the kernel clock remains authoritative.
const uptimeMs = native.boottime()
if (anchor.boot_id !== bootId || !Number.isSafeInteger(anchor.epoch_ms) ||
    !Number.isSafeInteger(anchor.boottime_ms) || anchor.epoch_ms <= 0 ||
    uptimeMs < anchor.boottime_ms || uptimeMs - anchor.boottime_ms > 604800000) {
  throw new Error('TLS clock anchor is missing, stale, or belongs to another boot; run initialize')
}
if (process.env.NODE_TLS_REJECT_UNAUTHORIZED === '0') {
  throw new Error('TLS clock requires certificate verification to remain enabled')
}
native.configure(anchor.epoch_ms, anchor.boottime_ms)
const createSecureContext = tls.createSecureContext
tls.createSecureContext = function (...args) {
  const context = Reflect.apply(createSecureContext, this, args)
  native.install(context.context._external)
  return context
}
syncBuiltinESMExports()
process.env.OSA_TLS_CLOCK_ACTIVE = 'real-time-anchored-to-device-boot'
