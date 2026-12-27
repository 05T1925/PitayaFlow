import {expect, test} from 'vitest'
import table from '../../../../packages/contracts/error-codes.json'
import {CODE_PATTERN, validateErrorCodes} from '../../../../packages/contracts/error-codes.mjs'

// PF-LV-M1 M16 (JS half): the web client reads error-codes.json once here; ErrorCodesTest.java reads it once
// on the Java side. Same rules: code format, unique codes, legacy sentences unique across the file, job an array.

const copy = () => structuredClone(table)

test('the shipped table passes the structure rules', () => {
  expect(validateErrorCodes(table)).toEqual([])
  expect(table.version).toBe('error-codes-1')
  expect(Object.keys(table).sort()).toEqual(['http', 'job', 'version'])
  expect(table.job).toEqual([])
  const codes = table.http.map(entry => entry.code)
  expect(new Set(codes).size).toBe(codes.length)
  for (const code of codes) expect(code).toMatch(CODE_PATTERN)
  const legacy = table.http.flatMap(entry => entry.legacy_reasons ?? [])
  expect(new Set(legacy).size).toBe(legacy.length)
  expect(codes.some(code => /^HTTP_\d+$/.test(code))).toBe(false)
})

test('a duplicate code is refused', () => {
  const doc = copy()
  doc.http.push({...doc.http[1]})
  expect(validateErrorCodes(doc).join('\n')).toContain('duplicate code UNAUTHORIZED')
})

test('a legacy sentence listed twice is refused', () => {
  const doc = copy()
  doc.http[0].legacy_reasons = ['resource not found']
  expect(validateErrorCodes(doc).join('\n')).toContain('legacy reason "resource not found"')
})

test('code format, status range, Chinese text, job and unknown fields are checked', () => {
  const cases = [
    [doc => { doc.http[0].code = 'bad-code' }, 'code must match'],
    [doc => { doc.http[0].code = 'A' + 'B'.repeat(40) }, 'code must match'],
    [doc => { doc.http[5].code = 'HTTP_409' }, 'fallback code'],
    [doc => { doc.http[0].status = 399 }, 'status must be an integer 400-599'],
    [doc => { doc.http[0].message_zh = 'bad request' }, 'message_zh must be non-empty Chinese'],
    [doc => { doc.http[1].message_zh = '请先登录 login required' }, 'repeats its legacy reason'],
    [doc => { doc.job = 'none' }, 'job must be an array'],
    [doc => { delete doc.job }, 'job must be an array'],
    [doc => { doc.http[0].hint = 'x' }, 'unknown field hint'],
    [doc => { doc.fallback = 'x' }, 'unknown top-level field fallback'],
    [doc => { doc.version = 'error-codes-2' }, 'version must be error-codes-1'],
  ]
  for (const [change, expected] of cases) {
    const doc = copy()
    change(doc)
    expect(validateErrorCodes(doc).join('\n')).toContain(expected)
  }
})
