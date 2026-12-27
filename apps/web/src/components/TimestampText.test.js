import {afterEach,expect,test} from 'vitest';
import {createApp,h,nextTick} from 'vue';
import TimestampText from './TimestampText.vue';

let app;
function mount(text){
  const seen=[];
  document.body.innerHTML='<div id="root"></div>';
  app=createApp({render:()=>h(TimestampText,{text,'onSeek':value=>seen.push(value)})});
  app.mount('#root');
  return seen;
}
afterEach(()=>{app?.unmount();app=null;});

test('renders valid timestamps as buttons and emits milliseconds',async()=>{
  const seen=mount('先看 [00:05]，再看 [1:00:00]。');
  const links=[...document.querySelectorAll('.ts-link')];
  expect(links.map(link=>link.textContent)).toEqual(['[00:05]','[1:00:00]']);
  links[0].click();
  await nextTick();
  expect(seen).toEqual([5000]);
});

test('leaves invalid labels and ordinary text untouched',()=>{
  mount('无效 [00:99] 与 [9:99:00] 保持原文');
  expect(document.querySelectorAll('.ts-link')).toHaveLength(0);
  expect(document.body.textContent).toContain('[00:99]');
  expect(document.body.textContent).toContain('[9:99:00]');
});
