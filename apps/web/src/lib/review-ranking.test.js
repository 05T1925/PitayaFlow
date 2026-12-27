import {expect,test} from 'vitest';
import {deriveQuestionView} from './review-ranking.js';

const questions = ['Q1','Q2','Q3','Q4','Q5'].map(id => ({id}));
const summary = {preparation:[4,3,2,1],preparation_top:[4,3,2],verification:[0]};

test('first screen, expanded order and original indices come only from server summary', () => {
  const view=deriveQuestionView(questions,summary);
  expect(view.top.map(item=>item.question.id)).toEqual(['Q5','Q4','Q3']);
  expect(view.rest.map(item=>item.question.id)).toEqual(['Q2','Q1']);
  expect(view.verification.map(item=>item.index)).toEqual([0]);
  expect(view.ranked.map(item=>item.index)).toEqual([4,3,2,1,0]);
  expect(view.total).toBe(5);
});

test('no server summary means no invented classification', () => {
  expect(deriveQuestionView(questions)).toEqual({top:[],rest:[],ranked:[],verification:[],total:0});
});
