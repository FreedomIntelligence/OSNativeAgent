import { writeFile } from 'node:fs/promises'
import { parseArgs } from 'node:util'
import { Context } from '@deepseek-ai/cordis'
import { AppfnBridgeService } from './dsh-osnative/lib/appfn-bridge.js'

const { values } = parseArgs({ options: {
  serial: { type: 'string' }, output: { type: 'string' }, 'allow-cart-write': { type: 'boolean' },
} })
if (!values.serial || !values.output || !values['allow-cart-write']) {
  throw new Error('Pass --serial, --output (new file), and --allow-cart-write; this is a reversible public-App reference, not a model run')
}
const context = new Context()
context.provide('osSessions', { owns: () => true })
const bridge = new AppfnBridgeService(context, { enabled: true, serial: values.serial, allowSideEffects: true })
const session = `transport-reference-${Date.now()}`
const evidence = { serial: values.serial, subject_model_calls: 0, calls: [], passed: false, restored: false }
async function call(functionId, parameters, callId, write = false) {
  const result = await bridge.execute({
    capabilityId: `com.dynamicworld.shopping/${functionId}`, providerPackage: 'com.dynamicworld.shopping',
    backend: 'ANDROID_APPFUNCTIONS', availability: 'blocked_build', sideEffect: write ? 'reversible' : 'none',
  }, parameters, { agent: { id: session }, callId, signal: new AbortController().signal })
  evidence.calls.push({ functionId, parameters, callId, result })
  return result
}
function requireSuccess(result) {
  if (result.status !== 'success') throw new Error(JSON.stringify(result.error))
  return result.data
}
let sku
try {
  const before = requireSuccess(await call('osnative.shopping.cart.get.v1', {}, 'before'))
  if (before.item_count?.[0] !== 0) throw new Error('Reference requires an empty cart; refusing to disturb current work')
  const catalog = requireSuccess(await call('osnative.shopping.search.v1', { limit: 1 }, 'catalog'))
  sku = catalog.products?.[0]?.sku?.[0]
  if (!sku) throw new Error('No available test SKU')
  const first = requireSuccess(await call('osnative.shopping.cart.add.v1', { sku, quantity: 1 }, 'add-once', true))
  const repeated = requireSuccess(await call('osnative.shopping.cart.add.v1', { sku, quantity: 1 }, 'add-once', true))
  if (first.duplicate?.[0] !== false || repeated.duplicate?.[0] !== true) throw new Error('Retry was not deduplicated')
  const mismatch = await call('osnative.shopping.cart.add.v1', { sku, quantity: 2 }, 'add-once', true)
  if (mismatch.status !== 'failed' || !mismatch.error?.message?.includes('idempotency_key_mismatch')) throw new Error('Conflicting reuse was not rejected')
  evidence.passed = true
} finally {
  try {
    if (sku) {
      requireSuccess(await call('osnative.shopping.cart.set_quantity.v1', { sku, quantity: 0 }, 'restore', true))
      const after = requireSuccess(await call('osnative.shopping.cart.get.v1', {}, 'after'))
      evidence.restored = after.item_count?.[0] === 0
    }
  } finally {
    await writeFile(values.output, JSON.stringify(evidence, null, 2) + '\n', { flag: 'wx', mode: 0o600 })
  }
}
if (!evidence.passed || !evidence.restored) throw new Error('Transport reference or cleanup did not pass')
console.log(JSON.stringify({ passed: true, restored: true, subject_model_calls: 0, output: values.output }))
