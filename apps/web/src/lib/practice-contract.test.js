import {expect,test} from 'vitest';
import {readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {resolve} from 'node:path';
import {pathToFileURL} from 'node:url';

const fixture=JSON.parse(readFileSync('packages/contracts/practice-review-cases.json','utf8'));
// The worker gate uses node:fs and import.meta.url; execute it outside Vite's URL rewriting.
const moduleUrl=pathToFileURL(resolve('packages/contracts/s2-review-protocol.mjs')).href;
const run=spawnSync(process.execPath,['--input-type=module','-e',`
  import {validReviewDraft} from ${JSON.stringify(moduleUrl)};
  const fixture=${JSON.stringify(fixture)};
  const cases=fixture.cases.map(item=>{
    const draft=structuredClone(fixture.draft),card=draft.questions[0].practice_card;
    Object.assign(card,item.patch);
    if(item.model_question_text)draft.questions[0].question_refs[0].text=item.model_question_text;
    for(const field of item.omit||[])delete card[field];
    return validReviewDraft(draft,2);
  });
  const kinds=Object.keys(fixture.kinds).map(kind=>{
    const draft=structuredClone(fixture.draft);draft.questions[0].practice_card.practice_kind=kind;
    return validReviewDraft(draft,2);
  });
  console.log(JSON.stringify({cases,kinds}));`],{encoding:'utf8'});
if(run.status!==0)throw new Error(run.stderr);
const results=JSON.parse(run.stdout);
test.each(fixture.cases)('practice structural contract: $name',item=>{
  expect(results.cases[fixture.cases.indexOf(item)]).toBe(item.structurally_valid);
});
test.each(Object.keys(fixture.kinds))('practice kind %s is accepted',kind=>{
  expect(results.kinds[Object.keys(fixture.kinds).indexOf(kind)]).toBe(true);
});
