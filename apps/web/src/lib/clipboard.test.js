import {expect, test, vi} from 'vitest'
import {copyText} from './clipboard.js'

// PF-LV-M1 C3 (M11, rule): a refused clipboard falls back to execCommand('copy') with a temporary textarea.

test('the async clipboard is used when it works', async () => {
  const writeText = vi.fn(async () => {})
  const doc = {execCommand: vi.fn()}
  expect(await copyText('report', {clipboard: {writeText}, doc})).toBe(true)
  expect(writeText).toHaveBeenCalledWith('report')
  expect(doc.execCommand).not.toHaveBeenCalled()
})

test('m11 a throwing writeText falls back to execCommand with the text in a textarea that is removed again', async () => {
  const seen = []
  document.execCommand = vi.fn(command => { seen.push([command, document.querySelector('textarea')?.value]); return true })
  const writeText = vi.fn(async () => { throw new window.DOMException('Document is not focused', 'NotAllowedError') })
  expect(await copyText('report text', {clipboard: {writeText}, doc: document})).toBe(true)
  expect(seen).toEqual([['copy', 'report text']])
  expect(document.querySelector('textarea')).toBeNull()
  delete document.execCommand
})

test('both refused: false, so the caller can offer the download', async () => {
  document.execCommand = vi.fn(() => false)
  expect(await copyText('x', {clipboard: undefined, doc: document})).toBe(false)
  document.execCommand = vi.fn(() => { throw new Error('unsupported') })
  expect(await copyText('x', {clipboard: {writeText: async () => { throw new Error('denied') }}, doc: document})).toBe(false)
  expect(document.querySelector('textarea')).toBeNull()
  delete document.execCommand
})
