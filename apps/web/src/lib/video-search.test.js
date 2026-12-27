import {expect,test} from 'vitest';
import {MAX_SEARCH_CHARS,SEARCH_HINT,searchFailureText,searchPath,searchScope} from './video-search.js';

// PF-LV-12: pure helpers behind the in-video search panel.
const video={video_id:'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',source_version:3,status:'PUBLISHED'};

test('paths encode the query and pick the mode from the exact-word switch',()=>{
  expect(searchPath(video,{query:'100% a_b & c',exact:false,scope:'public'}))
    .toBe(`/${video.video_id}/search?sourceVersion=3&q=100%25%20a_b%20%26%20c&mode=QUESTION`);
  expect(searchPath(video,{query:'哈希',exact:true,scope:'mine'}))
    .toBe(`/${video.video_id}/mine/search?sourceVersion=3&q=${encodeURIComponent('哈希')}&mode=KEYWORD`);
});

test('scope: published is public, an owned draft is mine, anything else has no search',()=>{
  expect(searchScope(video,false)).toBe('public');
  expect(searchScope(video,true)).toBe('public');
  expect(searchScope({...video,status:'DRAFT'},true)).toBe('mine');
  expect(searchScope({...video,status:'DRAFT'},false)).toBe(null);
  expect(searchScope({...video,status:'WITHDRAWN'},true)).toBe(null);
  expect(searchScope(null,true)).toBe(null);
});

test('wording: the hint never claims an answer, failures are readable',()=>{
  expect(SEARCH_HINT).toBe('相关片段，不代表已回答你的问题');
  expect(MAX_SEARCH_CHARS).toBe(100);
  expect(searchFailureText(400)).toContain('1～100');
  expect(searchFailureText(404)).toContain('刷新');
  expect(searchFailureText(500)).toContain('500');
});
