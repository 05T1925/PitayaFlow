import {expect,test} from 'vitest';
import contract from '../../../../packages/contracts/review-degradation-reasons.json';
import {DEGRADATION_LABELS,degradationLabel,degradationView} from './review-degradations.js';

test('every backend reason has exactly one Chinese label', () => {
  expect(Object.keys(DEGRADATION_LABELS).sort()).toEqual(Object.keys(contract.reasons).sort());
  for (const [code, text] of Object.entries(contract.reasons)) expect(DEGRADATION_LABELS[code]).toBe(text);
});

test('an unknown code is shown as unregistered instead of disappearing', () => {
  expect(degradationLabel('coverage_ungrounded')).toBe(contract.reasons.coverage_ungrounded);
  expect(degradationLabel('brand_new_reason')).toContain('未登记原因');
  expect(degradationLabel('brand_new_reason')).toContain('brand_new_reason');
});

test('degradations become per-question rows with dropped counts', () => {
  const view = degradationView({
    refs_dropped: 3, points_dropped: 1, uncovered_segments: 2,
    questions: [{id: 'q-1'}, {id: 'q-2'}],
    degradations: [
      {question_id: 'q-2', dropped_question_refs: 0, dropped_answer_refs: 2, dropped_points: 1,
        reasons: ['coverage_ungrounded', 'no_grounded_coverage']},
      {question_id: 'unassigned', dropped_question_refs: 1, dropped_answer_refs: 0, dropped_points: 0,
        reasons: ['segment_unknown']},
    ],
  });
  expect(view.summary).toBe('3 条引用未通过校验，1 条覆盖点无原话锚点，2 段未归入题目，2 个题组有降级');
  expect(view.items.map(item => item.label)).toEqual(['Q2', '未分配段落']);
  expect(view.items[0].droppedRefs).toBe(2);
  expect(view.items[0].droppedPoints).toBe(1);
  expect(view.items[0].reasons[0]).toEqual({code: 'coverage_ungrounded', text: contract.reasons.coverage_ungrounded});
});

test('a report without degradations stays empty', () => {
  expect(degradationView({questions: [], degradations: []})).toEqual({items: [], summary: ''});
  expect(degradationView(null)).toEqual({items: [], summary: ''});
});
