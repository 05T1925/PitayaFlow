import test from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { baseEnv, stopOwnedTree } from '../attempt-host.mjs'

test('POSIX group stop confirms an injected kill and root exit after polling ESRCH', async () => {
  const child = { pid: 424242, exitCode: null, signalCode: null }
  let polls = 0
  const result = await stopOwnedTree(child, {
    platform: 'linux',
    timeoutMs: 300,
    killGroup: (pid, signal) => {
      assert.equal(pid, 424242)
      if (signal === 'SIGKILL') {
        child.signalCode = 'SIGKILL'
        return
      }
      assert.equal(signal, 0)
      polls += 1
      if (polls >= 2) {
        throw Object.assign(new Error('no such process'), { code: 'ESRCH' })
      }
    },
  })
  assert.equal(polls, 2)
  assert.equal(result.descendants_stop_confirmed, true)
  assert.equal(result.tree_stop_confirmed, true)
  assert.equal(result.reason, 'group_stop_confirmed')
})

test('POSIX group stop reports a bounded timeout when group stays alive or root never exits', async () => {
  const child = { pid: 424243, exitCode: null, signalCode: null }
  const result = await stopOwnedTree(child, { platform: 'linux', timeoutMs: 40, killGroup: () => {} })
  assert.equal(result.command_succeeded, true)
  assert.equal(result.tree_stop_confirmed, false)
  assert.equal(result.reason, 'group_stop_timeout')
})

test('POSIX real process group is reaped before cleanup is confirmed', async () => {
  if (process.platform === 'win32') return
  const child = spawn(process.execPath, ['-e', 'setInterval(() => {}, 10000)'], {
    detached: true,
    stdio: 'ignore',
  })
  try {
    const result = await stopOwnedTree(child, { timeoutMs: 1500 })
    assert.equal(result.descendants_stop_confirmed, true)
    assert.equal(result.tree_stop_confirmed, true)
    assert.equal(result.reason, 'group_stop_confirmed')
  } finally {
    if (child.exitCode === null && child.signalCode === null) {
      try { process.kill(-child.pid, 'SIGKILL') } catch {}
    }
  }
})

test('baseEnv carries platform-neutral runtime certificate and locale keys without HOME', () => {
  const keys = ['TMPDIR', 'LANG', 'LC_ALL', 'NODE_EXTRA_CA_CERTS', 'SSL_CERT_FILE', 'SSL_CERT_DIR']
  const previous = Object.fromEntries(keys.map(key => [key, process.env[key]]))
  const previousHome = process.env.HOME
  try {
    for (const key of keys) process.env[key] = 'test-' + key.toLowerCase()
    process.env.HOME = '/should-not-cross-boundary'
    const env = baseEnv()
    for (const key of keys) assert.equal(env[key], 'test-' + key.toLowerCase())
    assert.equal(env.HOME, undefined)
  } finally {
    for (const key of keys) {
      if (previous[key] === undefined) delete process.env[key]
      else process.env[key] = previous[key]
    }
    if (previousHome === undefined) delete process.env.HOME
    else process.env.HOME = previousHome
  }
})
