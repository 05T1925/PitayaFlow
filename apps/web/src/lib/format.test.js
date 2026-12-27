import {describe, expect, test} from 'vitest'
import {formatClock, formatCount, formatDateTime, formatDuration, formatStamp, formatTimecode} from './format.js'

describe('formatTimecode', () => {
  test('75m03s formats as 1:15:03 in UI and 01:15:03 in export mode', () => {
    expect(formatTimecode(4_503_000)).toBe('1:15:03')
    expect(formatTimecode(4_503_000, {padHours: true})).toBe('01:15:03')
    expect(formatTimecode(65_000)).toBe('01:05')
    expect(formatTimecode(65_000, {padHours: true})).toBe('00:01:05')
  })
})

describe('formatDuration', () => {
  test('zero is a zero-length clip', () => expect(formatDuration(0)).toBe('00:00'))
  test('59 seconds stays below one minute', () => expect(formatDuration(59_000)).toBe('00:59'))
  test('exactly one minute rolls the minute field', () => expect(formatDuration(60_000)).toBe('01:00'))
  test('one hour switches to H:MM:SS', () => expect(formatDuration(3_600_000)).toBe('1:00:00'))
  test('sub-second precision is floored', () => expect(formatDuration(59_999)).toBe('00:59'))
})

describe('formatStamp', () => {
  test('transcript position keeps total minutes', () => expect(formatStamp(3_723_000)).toBe('62:03'))
  test('millisecond mode pads to three digits', () => expect(formatStamp(61_007, {millis: true})).toBe('01:01.007'))
})

describe('formatClock', () => {
  test('rounds to the nearest second', () => expect(formatClock(59_600)).toBe('01:00'))
})

describe('formatCount', () => {
  test('below ten thousand stays exact', () => expect(formatCount(9_999)).toBe('9999'))
  test('ten thousand boundary keeps one decimal', () => expect(formatCount(10_000)).toBe('1.0万'))
  test('twelve thousand abbreviates', () => expect(formatCount(12_000)).toBe('1.2万'))
  test('one hundred million uses 亿', () => expect(formatCount(100_000_000)).toBe('1.0亿'))
})

describe('formatDateTime', () => {
  test('formats with Intl instead of hand-written padding', () => {
    const text = formatDateTime('2026-11-06T00:00:00Z', {timeZone: 'UTC'})
    expect(text).toContain('2026')
    expect(text).not.toContain('T00:00:00Z')
  })
  test('invalid input is returned unchanged', () => expect(formatDateTime('not-a-date')).toBe('not-a-date'))
})
