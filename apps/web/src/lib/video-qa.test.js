import {expect, test} from 'vitest'
import {MAX_TURNS, QA_POLL_CAP_MS, VERDICTS, followUpBlocker, isActiveQaJob, pollDelay, qaFailureText, qaKey, qaRefusalText, selfHealing} from './video-qa.js'

// PF-LV-13 E: the pure rules behind the 问视频 panel. The component owns requests, polling and guards.

test('polling backs off from the base and never waits longer than 15 s', () => {
  expect(QA_POLL_CAP_MS).toBe(15000)
  expect([0, 1, 2, 3, 4, 5, 9].map(attempt => pollDelay(attempt, 1000))).toEqual([1000, 2000, 4000, 8000, 15000, 15000, 15000])
  expect(pollDelay(0, 5)).toBe(5)
  expect(pollDelay(40, 1000)).toBe(15000)
})

test('only network errors, 408, 429 and 5xx heal by themselves; any other 4xx is terminal', () => {
  for (const status of [undefined, null, 0, 408, 429, 500, 502, 503]) expect(selfHealing(status)).toBe(true)
  for (const status of [400, 401, 403, 404, 409, 410, 422]) expect(selfHealing(status)).toBe(false)
})

test('a job is in progress only while QUEUED or RUNNING', () => {
  expect(isActiveQaJob({status: 'QUEUED'})).toBe(true)
  expect(isActiveQaJob({status: 'RUNNING'})).toBe(true)
  for (const status of ['SUCCEEDED', 'FAILED', 'CANCELLED']) expect(isActiveQaJob({status})).toBe(false)
  expect(isActiveQaJob(null)).toBe(false)
})

test('every refusal the endpoint returns has its own visible wording', () => {
  expect(qaRefusalText(429, 'QA_BUSY')).toContain('2 个问题')
  expect(qaRefusalText(409, 'THREAD_FULL')).toContain(`${MAX_TURNS} 轮`)
  expect(qaRefusalText(409, 'THREAD_STALE')).toContain('视频已更新')
  expect(qaRefusalText(409, 'TURN_IN_PROGRESS')).toContain('上一轮还在回答')
  expect(qaRefusalText(409, 'video source version changed')).toContain('视频已更新')
  expect(qaRefusalText(503, 'QA_MODEL_UNCONFIGURED')).toContain('暂未开启')
  expect(qaRefusalText(404, 'resource not found')).toContain('不可见')
  expect(qaRefusalText(401, null)).toContain('登录')
  expect(qaRefusalText(400, 'question must be 1 to 200 characters')).toContain('200')
  expect(qaRefusalText(418, 'TEAPOT')).toBe('提问失败（418 TEAPOT）')
})

test('a failed turn explains its code, and an unknown code stays visible', () => {
  expect(qaFailureText('VIDEO_VERSION_CHANGED')).toContain('新版本')
  expect(qaFailureText('VIDEO_WITHDRAWN')).toContain('撤回')
  expect(qaFailureText('QA_CITATION_FOREIGN')).toContain('整份拒绝')
  expect(qaFailureText('EXECUTION_DEADLINE')).toContain('超时')
  expect(qaFailureText('SOMETHING_NEW')).toContain('SOMETHING_NEW')
  expect(qaFailureText(null)).toBe('原因未知')
})

test('follow-up is blocked, with a reason, while a turn runs, when the thread is full or stale', () => {
  const turn = status => ({turn_id: status, status})
  expect(followUpBlocker(null, null)).not.toBe('')
  expect(followUpBlocker({read_only: false, turns: [turn('ANSWERED')]}, null)).toBe('')
  expect(followUpBlocker({read_only: false, turns: [turn('ANSWERED')]}, {jobId: 'j'})).toContain('上一轮还在回答')
  expect(followUpBlocker({read_only: false, turns: [turn('PENDING')]}, null)).toContain('上一轮还在回答')
  expect(followUpBlocker({read_only: false, turns: Array.from({length: MAX_TURNS}, () => turn('ANSWERED'))}, null)).toContain(`${MAX_TURNS} 轮`)
  expect(followUpBlocker({read_only: true, notice: '视频已更新', turns: [turn('ANSWERED')]}, null)).toContain('视频已更新')
})

test('feedback offers exactly the three server verdicts', () => {
  expect(VERDICTS.map(item => item.value)).toEqual(['HELPFUL', 'WRONG_EVIDENCE', 'NOT_HELPFUL'])
})

test('one idempotency key per click, in the shape the endpoint accepts', () => {
  const first = qaKey(), second = qaKey()
  expect(first).toMatch(/^[A-Za-z0-9_-]{8,100}$/)
  expect(first).not.toBe(second)
})
