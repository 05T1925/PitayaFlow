import {expect,test} from 'vitest';
import {applySpeakerMap,speakerSummary} from './speaker-map.js';

// Synthetic only: three machine speakers, every role still unknown except one answer.
const segments=()=>[
  {id:'s1',startMs:0,endMs:1000,speakerId:'speaker-0',role:'UNKNOWN',text:'合成一'},
  {id:'s2',startMs:1000,endMs:4000,speakerId:'speaker-1',role:'UNKNOWN',text:'合成二'},
  {id:'s3',startMs:4000,endMs:4500,speakerId:'speaker-0',role:'UNKNOWN',text:'合成三'},
  {id:'s4',startMs:5000,endMs:5200,speakerId:'speaker-2',role:'UNKNOWN',text:'合成四'},
  {id:'s5',startMs:6000,endMs:8000,speakerId:'speaker-1',role:'ME',text:'合成五'},
];

test('speakerSummary totals each speaker in order of first appearance',()=>{
  const summary=speakerSummary(segments());
  expect(summary.map(item=>item.speakerId)).toEqual(['speaker-0','speaker-1','speaker-2']);
  expect(summary[0]).toMatchObject({count:2,durationMs:1500,firstStartMs:0,longestIds:['s1','s3'],roles:{ME:0,INTERVIEWER:0,UNKNOWN:2}});
  expect(summary[1]).toMatchObject({count:2,durationMs:5000,firstStartMs:1000,longestIds:['s2','s5'],roles:{ME:1,INTERVIEWER:0,UNKNOWN:1}});
  expect(summary[2]).toMatchObject({count:1,durationMs:200,firstStartMs:5000,longestIds:['s4']});
  expect(Object.keys(summary[0])).not.toContain('text');
});

test('speakerSummary keeps at most three longest ids and survives a missing speaker id',()=>{
  const many=[0,1,2,3].map(index=>({id:`m${index}`,startMs:index*1000,endMs:index*1000+100*(index+1),speakerId:'speaker-0',role:'UNKNOWN'}));
  many.push({id:'loose',startMs:9000,endMs:9100,role:'UNKNOWN'});
  const summary=speakerSummary(many);
  expect(summary[0].longestIds).toEqual(['m3','m2','m1']);
  expect(summary[1]).toMatchObject({speakerId:'',count:1});
  expect(speakerSummary(undefined)).toEqual([]);
});

test('applySpeakerMap maps listed speakers, leaves the rest and never edits its input',()=>{
  const input=segments(),before=JSON.stringify(input);
  const mapped=applySpeakerMap(input,{'speaker-0':'INTERVIEWER','speaker-1':'ME'});
  expect(mapped.map(item=>item.role)).toEqual(['INTERVIEWER','ME','INTERVIEWER','UNKNOWN','ME']);
  expect(mapped[3]).toEqual(input[3]);
  expect(mapped).not.toBe(input);
  mapped.forEach((item,index)=>expect(item).not.toBe(input[index]));
  expect(JSON.stringify(input)).toBe(before);
});

test('an unknown role value is ignored instead of written',()=>{
  const mapped=applySpeakerMap(segments(),{'speaker-0':'BOSS','speaker-2':'UNKNOWN','speaker-9':'ME'});
  expect(mapped.map(item=>item.role)).toEqual(['UNKNOWN','UNKNOWN','UNKNOWN','UNKNOWN','ME']);
  expect(applySpeakerMap(segments(),null).map(item=>item.role)).toEqual(['UNKNOWN','UNKNOWN','UNKNOWN','UNKNOWN','ME']);
});
