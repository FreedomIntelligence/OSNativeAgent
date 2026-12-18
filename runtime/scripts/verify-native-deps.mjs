// Host-only smoke check: no Android connection or model requests.
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'

const require = createRequire(import.meta.url)
const baseRequire = createRequire(require.resolve('@deepseek-ai/dsh-base'))
const subprocessRequire = createRequire(baseRequire.resolve('@deepseek-ai/dsh-subprocess-local'))
const pty = subprocessRequire('node-pty')
const koffi = subprocessRequire('koffi')

if (process.platform !== 'linux') throw new Error('This setup smoke check targets Linux')
const libc = koffi.load('libc.so.6')
assert.equal(libc.func('int getpid()')(), process.pid)

await new Promise((resolve, reject) => {
  const child = pty.spawn('/bin/sh', ['-c', 'printf OSNATIVE_PTY_OK'], {
    name: 'xterm', cols: 80, rows: 24, cwd: process.cwd(), env: process.env,
  })
  let output = ''
  const timer = setTimeout(() => {
    child.kill()
    reject(new Error('PTY smoke check timed out'))
  }, 10000)
  child.onData(data => { output += data })
  child.onExit(({ exitCode }) => {
    clearTimeout(timer)
    try {
      assert.equal(exitCode, 0)
      assert.match(output, /OSNATIVE_PTY_OK/)
      resolve()
    } catch (error) { reject(error) }
  })
})
console.log('Native dependency checks passed: koffi getpid + node-pty subprocess')
