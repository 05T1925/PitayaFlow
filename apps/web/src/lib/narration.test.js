import {expect,test} from 'vitest';
import {acceptRefusalText,coverageText,isActiveJob,jobStatusText,narrationFailureText,narrationKey,originLabel} from './narration.js';

test('origin labels: only ASR rows are automatic',()=>{
  expect(originLabel({origin:'ASR'})).toBe('自动转写');
  expect(originLabel({origin:'SYNTHETIC_SCRIPT'})).toBe('合成片段');
  expect(originLabel({})).toBe('来源待确认');
});

test('coverage text separates no speech from failure',()=>{
  expect(coverageText({status:'SUCCEEDED'})).toContain('已生成讲解文字');
  expect(coverageText({status:'NO_SPEECH'})).toContain('没有识别到语音');
  expect(coverageText({status:'NO_SPEECH'})).toContain('可直接发布');
  expect(coverageText({status:'FAILED',failure_code:'ASR_RETRY_EXHAUSTED'})).toContain('自动转写失败');
  expect(coverageText({status:'FAILED',failure_code:'ASR_RETRY_EXHAUSTED'})).not.toContain('没有识别到语音');
  expect(coverageText(null)).toBe('');
});

test('failure and refusal codes read as Chinese reasons, unknown codes stay visible',()=>{
  expect(narrationFailureText('VIDEO_VERSION_CHANGED')).toContain('新版本');
  expect(narrationFailureText('VIDEO_STATE_CHANGED')).toContain('发布或撤回');
  expect(narrationFailureText('DEADLINE')).toContain('超时');
  expect(narrationFailureText('SOMETHING_NEW')).toContain('SOMETHING_NEW');
  expect(acceptRefusalText(409,'ASR_DURATION_LIMIT')).toContain('超过当前实例允许的课程转写时长');
  expect(acceptRefusalText(409,'ASR_UNCONFIGURED')).toContain('未配置');
  expect(acceptRefusalText(404,'resource not found')).toContain('不存在');
});

test('job status helpers',()=>{
  expect(isActiveJob({status:'QUEUED'})).toBe(true);expect(isActiveJob({status:'RUNNING'})).toBe(true);
  expect(isActiveJob({status:'SUCCEEDED'})).toBe(false);expect(isActiveJob(null)).toBe(false);
  expect(jobStatusText({status:'RUNNING'})).toContain('转写中');
  expect(jobStatusText({status:'FAILED',failure_code:'DEADLINE'})).toContain('超时');
  expect(narrationKey()).toMatch(/^narration_[A-Za-z0-9]{32}$/);
  expect(narrationKey()).not.toBe(narrationKey());
});
