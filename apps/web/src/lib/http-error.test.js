import {expect, test} from 'vitest'
import table from '../../../../packages/contracts/error-codes.json'
import {HttpError, NETWORK_TEXT, codeOf, errorText, httpError, readHttpError} from './http-error.js'

// PF-LV-M1 B6: one reader for every api() helper. Text always comes from the error table; the body is never shown.

const text = code => table.http.find(entry => entry.code === code).message_zh
const response = (status, body) => ({ok: false, status, text: async () => (typeof body === 'string' ? body : JSON.stringify(body))})

test('the C4 envelope gives the table text and the code', async () => {
  const failure = await httpError(response(409, {status: 409, code: 'VIDEO_VERSION_CHANGED', message: text('VIDEO_VERSION_CHANGED')}))
  expect(failure).toBeInstanceOf(HttpError)
  expect(failure.status).toBe(409)
  expect(failure.code).toBe('VIDEO_VERSION_CHANGED')
  expect(failure.message).toBe(`${text('VIDEO_VERSION_CHANGED')}（VIDEO_VERSION_CHANGED）`)
})

test('an HTTP_<status> fallback keeps the server text only when it is a table text', async () => {
  const fallback = await readHttpError(response(409, {status: 409, code: 'HTTP_409', message: text('CONFLICT')}))
  expect(fallback).toMatchObject({status: 409, code: 'HTTP_409', text: text('CONFLICT')})
  const forged = await readHttpError(response(409, {status: 409, code: 'HTTP_409', message: 'raw english detail from somewhere'}))
  expect(forged.text).toBe(text('CONFLICT'))
})

test('the body is never pasted into the text', async () => {
  const cases = [
    response(500, 'java.lang.IllegalStateException: secret path C:/x at dev.pitayaflow'),
    response(400, {status: 400, error: 'Bad Request', path: '/api/v1/x', message: 'invalid widget sprocket'}),
    response(409, {error: 'conflict'}),
    response(404, ''),
  ]
  for (const item of cases) {
    const failure = await httpError(item)
    expect(failure.message).not.toMatch(/IllegalState|secret|sprocket|conflict|Bad Request/)
    expect(failure.message).toMatch(/[\u4e00-\u9fff]/)
    expect(failure.message).toContain(`HTTP_${item.status}`)
    expect(failure.code).toBeNull()
  }
})

test('old bodies during the D-7 transition: a registered sentence or code maps to its code and is kept as reason', async () => {
  const sentence = await readHttpError(response(409, {status: 409, code: 'video source version changed'}))
  expect(sentence).toMatchObject({code: 'VIDEO_VERSION_CHANGED', reason: 'video source version changed', text: text('VIDEO_VERSION_CHANGED')})
  const message = await readHttpError(response(400, {status: 400, message: 'invalid answer assignment'}))
  expect(message).toMatchObject({code: 'OUTLINE_ANSWER_ASSIGNMENT_INVALID', reason: 'invalid answer assignment'})
  const local = await readHttpError(response(429, {status: 429, code: 'QA_BUSY'}))
  expect(local).toMatchObject({code: 'QA_BUSY', reason: 'QA_BUSY', text: text('QA_BUSY')})
  expect(codeOf('resource not found')).toBe('NOT_FOUND')
  expect(codeOf('no such sentence')).toBeNull()
})

test('the transcript start keeps its own ASR_UNCONFIGURED explanation', async () => {
  const own = '未配置转写服务：请设置 PF_ASR_ENDPOINT 与 PF_ASR_API_KEY'
  const failure = await httpError(response(409, {code: 'ASR_UNCONFIGURED', message: own}))
  expect(failure.message).toBe(`${own}（ASR_UNCONFIGURED）`)
  const plain = await httpError(response(409, {status: 409, code: 'ASR_UNCONFIGURED'}))
  expect(plain.message).toContain(text('ASR_UNCONFIGURED'))
})

test('generic texts by status and the network case', () => {
  expect(errorText(404)).toBe(text('NOT_FOUND'))
  expect(errorText(416)).toBe(text('BAD_REQUEST'))
  expect(errorText(502)).toBe(text('INTERNAL_SERVER_ERROR'))
  expect(errorText(503, 'QA_MODEL_UNCONFIGURED')).toBe(text('QA_MODEL_UNCONFIGURED'))
  expect(errorText(undefined)).toBe(NETWORK_TEXT)
  expect(new HttpError(undefined).message).toBe(NETWORK_TEXT)
})

test('a body that cannot be read still gives the status text', async () => {
  const broken = {ok: false, status: 503, text: async () => { throw new Error('stream aborted') }}
  const failure = await httpError(broken)
  expect(failure.message).toBe(`${text('SERVICE_UNAVAILABLE')}（HTTP_503）`)
  const jsonOnly = await httpError({ok: false, status: 409, json: async () => ({status: 409, code: 'THREAD_FULL'})})
  expect(jsonOnly.code).toBe('THREAD_FULL')
})
