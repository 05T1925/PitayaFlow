// Offline worker substitute only. The actual AttemptHost and bridge main own quotas, frame and cleanup.
import { EventEmitter } from 'node:events'
import { readFileSync } from 'node:fs'
import { main } from '../bridge.mjs'
import { AttemptHost } from '../attempt-host.mjs'

const draft = JSON.parse(readFileSync('packages/contracts/practice-review-cases.json', 'utf8')).draft
class Worker extends EventEmitter {
  connected = true
  pid = undefined
  exitCode = null
  signalCode = null
  constructor(policy) { super(); this.policy = policy }
  send(command, callback) {
    queueMicrotask(() => {
      if (command.type === 'start') this.emit('message', { type: 'started' })
      if (command.type === 'run') this.emit('message', { type: 'result', provider: 'pf-scripted', model: 'pf-scripted',
        response_model: 'unrecorded', draft, registered_tools: ['read_review_transcript'], validation: { usable: true },
        output_bytes: Buffer.byteLength(JSON.stringify(draft)), tool_calls: 1,
        request_audit: { version: this.policy.version, mounted: true, limit: this.policy.max_model_requests,
          admitted: 2, denied: 0, reason: 'none' } })
      if (command.type === 'close') this.emit('message', { type: 'closed' })
      callback?.(null)
    })
  }
  disconnect() { this.connected = false; this.exitCode = 0; this.emit('exit', 0, null) }
}
await main(spec => new AttemptHost(spec, { forkWorker: () => new Worker(spec.executionPolicy) }))
