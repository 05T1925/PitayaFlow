import {expect,test} from 'vitest';
import {stageLabel,elapsedSeconds,isActiveStatus,failureText,explainConflict} from './review-stage.js';

test('stage labels cover the three derivable stages and ignore unknown values', () => {
  expect(stageLabel('starting')).toBe('启动中');
  expect(stageLabel('working')).toBe('读取转写 · 生成中');
  expect(stageLabel('verifying')).toBe('校验中');
  expect(stageLabel(undefined)).toBe('');
  expect(stageLabel('other')).toBe('');
});

test('elapsed seconds never go negative and stay null without a server timestamp', () => {
  expect(elapsedSeconds(1_000, 4_600)).toBe(3);
  expect(elapsedSeconds(1_000, 1_400)).toBe(0);
  expect(elapsedSeconds(5_000, 4_000)).toBe(0);
  expect(elapsedSeconds(undefined, 4_000)).toBeNull();
  expect(elapsedSeconds(1_000, Number.NaN)).toBeNull();
});

test('only queued and running jobs keep a live stage', () => {
  expect(isActiveStatus('QUEUED')).toBe(true);
  expect(isActiveStatus('RUNNING')).toBe(true);
  expect(isActiveStatus('SUCCEEDED')).toBe(false);
  expect(isActiveStatus('FAILED')).toBe(false);
  expect(isActiveStatus(undefined)).toBe(false);
});

test('failure codes get readable text without hiding unknown ones', () => {
  expect(failureText('EVIDENCE_NOT_READ')).toContain('没有读取转写');
  expect(failureText('REVIEW_DRAFT_REJECTED')).toContain('复盘契约');
  expect(failureText('CANCELLED')).toContain('任务已取消');
  expect(failureText('SOMETHING_NEW')).toBe('SOMETHING_NEW');
  expect(failureText('')).toBe('');
});

// PF-MR2-08 C1: a draft the worker rejects now keeps the structural code PF-STABLE-01 defined; none of
// them may fall back to the raw code on the page.
test('the three structural draft codes read as Chinese', () => {
  for (const code of ['EMPTY_QUESTIONS', 'QUESTION_COUNT_MISMATCH', 'QUESTION_OUTLINE_MISMATCH']) {
    expect(failureText(code)).not.toBe(code);
    expect(failureText(code)).toContain('未生成报告');
  }
  expect(failureText('EMPTY_QUESTIONS')).toContain('没有任何题目');
  expect(failureText('QUESTION_COUNT_MISMATCH')).toContain('题数');
  expect(failureText('QUESTION_OUTLINE_MISMATCH')).toContain('题目边界');
});

// PF-CONFIRM-02 C: the two outline conflicts read as Chinese, keep the code, and nothing else changes.
test('outline conflicts get Chinese text and other messages pass through unchanged', () => {
  expect(failureText('OUTLINE_STALE_RESET_REQUIRED')).toContain('重新保存一次题目边界');
  expect(failureText('OUTLINE_REVISION_CONFLICT')).toContain('修订号对不上');
  const stale = explainConflict('409 {"status":409,"message":"OUTLINE_STALE_RESET_REQUIRED"}');
  expect(stale).toContain('题目边界基于旧的转写修订');
  expect(stale).toContain('（OUTLINE_STALE_RESET_REQUIRED）');
  expect(stale).not.toContain('409');
  expect(explainConflict('409 OUTLINE_REVISION_CONFLICT')).toContain('请刷新后重新保存题目边界');
  expect(explainConflict('500 boom')).toBe('500 boom');
  expect(explainConflict(undefined)).toBe('');
});

// PF-MR2-05 C: the two outline 400s are English on the wire; the page shows Chinese and keeps the raw text.
test('invalid question/answer assignment get a Chinese fallback', () => {
  const question = explainConflict('400 {"status":400,"message":"invalid question assignment"}');
  expect(question).toContain('被设为“问题”，但它现在不是面试官');
  expect(question).toContain('（invalid question assignment）');
  expect(question.startsWith('400')).toBe(false);
  expect(explainConflict('400 invalid answer assignment')).toContain('它现在不是“我”');
});
