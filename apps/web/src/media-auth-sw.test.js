import {readFileSync} from 'node:fs';
import {resolve} from 'node:path';
import {runInNewContext} from 'node:vm';
import {expect,test} from 'vitest';

const script=readFileSync(resolve(process.cwd(),'apps/web/public/media-auth-sw.js'),'utf8');
const origin='http://127.0.0.1:19090';
const clients=new Map([
  ['tab-a',{id:'tab-a',url:`${origin}/`,postMessage:(_message,ports)=>ports[0].postMessage({token:''})}],
  ['tab-b',{id:'tab-b',url:`${origin}/`,postMessage:(_message,ports)=>ports[0].postMessage({token:''})}]
]);
class TestChannel {
  constructor(){this.port1={onmessage:null,close(){}};this.port2={postMessage:data=>queueMicrotask(()=>this.port1.onmessage?.({data}))};}
}
function worker(){
  const handlers={};const requests=[];
  const self={location:{origin},clients:{get:async id=>clients.get(id)},addEventListener:(name,handler)=>{handlers[name]=handler},skipWaiting:async()=>{}};
  self.clients.claim=async()=>{};
  runInNewContext(script,{self,URL,Map,Headers,Request,Response,MessageChannel:TestChannel,setTimeout,clearTimeout,fetch:async request=>{
    requests.push(request);
    const owner=request.headers.get('Authorization')?.slice(7);
    const media=/\/(?:media|videos)\/a\//.test(new URL(request.url).pathname)?'owner-a':'owner-b';
    const published=/\/(?:public\/)?videos\/a\//.test(new URL(request.url).pathname);
    return new Response('',{status:owner===media||(!owner&&published)?206:404});
  }});
  const message=(id,token)=>handlers.message({source:clients.get(id),data:{type:'PF_TOKEN',token}});
  const play=async(id,resource='a',kind='media')=>{
    let reply;handlers.fetch({clientId:id,request:new Request(`${origin}/api/v1/${kind}/${resource}/play`,{headers:{Range:'bytes=100-199'},mode:'cors'}),respondWith:value=>{reply=value}});
    return reply;
  };
  const request=async(id,path,headers={})=>{
    let reply;handlers.fetch({clientId:id,request:new Request(`${origin}${path}`,{headers,mode:'cors'}),respondWith:value=>{reply=value}});
    return reply;
  };
  return {message,play,request,requests};
}
test('media auth stays with the issuing tab and survives worker restart by client handshake',async()=>{
  const first=worker();first.message('tab-a','owner-a');first.message('tab-b','owner-b');
  expect((await first.play('tab-a','a')).status).toBe(206);
  expect((await first.play('tab-a','b')).status).toBe(404);
  expect((await first.play('tab-b','b')).status).toBe(206);
  first.message('tab-b','');
  expect((await first.play('tab-a','a')).status).toBe(206);
  expect((await first.play('tab-b','b')).status).toBe(401);
  expect(first.requests[0].headers.get('Range')).toBe('bytes=100-199');
  expect(first.requests[0].mode).toBe('cors');
  expect(first.requests[0].redirect).toBe('manual');
  const restarted=worker();
  clients.get('tab-a').postMessage=(message,ports)=>{expect(message.type).toBe('PF_TOKEN_REQUEST');ports[0].postMessage({token:'owner-a'});};
  clients.get('tab-b').postMessage=(_message,ports)=>ports[0].postMessage({token:''});
  expect((await restarted.play('tab-a','a')).status).toBe(206);
  expect((await restarted.play('tab-b','b')).status).toBe(401);
  expect((await restarted.play('unknown','a')).status).toBe(401);
  expect((await restarted.play('', 'a')).status).toBe(401);
});
test('public video range requests receive only the issuing viewer token',async()=>{
  const current=worker();current.message('tab-a','owner-a');current.message('tab-b','owner-b');
  expect((await current.play('tab-a','a','videos')).status).toBe(206);
  expect((await current.play('tab-b','a','videos')).status).toBe(404);
  expect(current.requests[0].headers.get('Range')).toBe('bytes=100-199');
});

test('cover requests use the tab-scoped token when signed in and allow anonymous public cover passthrough',async()=>{
  // The previous test rewires tab-a's handshake to return a token; restore the empty reply.
  clients.get('tab-a').postMessage=(_message,ports)=>ports[0].postMessage({token:''});
  const current=worker();current.message('tab-a','owner-a');current.message('tab-b','owner-b');
  expect((await current.request('tab-a','/api/v1/videos/a/cover?sourceVersion=1')).status).toBe(206);
  expect((await current.request('tab-b','/api/v1/videos/a/cover?sourceVersion=1')).status).toBe(404);
  const authorisation=current.requests.at(-1).headers.get('Authorization');
  expect(authorisation).toBe('Bearer owner-b');
  current.message('tab-a','');
  // Anonymous cover passthrough sends no Authorization header (backend verifies PUBLISHED status).
  const anonCover=await current.request('tab-a','/api/v1/videos/a/cover?sourceVersion=1');
  expect(anonCover.status).toBe(206);
  expect(current.requests.at(-1).headers.get('Authorization')).toBeNull();
  for (const path of ['/api/v1/videos/a/play', '/api/v1/public/videos/a/playback', '/api/v1/public/videos/a/keyframes/f/image']) {
    const response=await current.request('tab-a',path,{Range:'bytes=100-199'});
    expect(response.status).toBe(206);
    expect(current.requests.at(-1).headers.get('Authorization')).toBeNull();
    expect(current.requests.at(-1).headers.get('Range')).toBe('bytes=100-199');
    expect((await current.request('tab-b',path)).status).toBe(404);
    expect(current.requests.at(-1).headers.get('Authorization')).toBe('Bearer owner-b');
  }
  expect((await current.play('tab-a','unpublished','public/videos')).status).toBe(404);
  // Private media playback still strictly fails closed without a token.
  expect((await current.play('tab-a','a')).status).toBe(401);
  // Non-media paths are never intercepted: the worker must not fetch them on its own.
  const before=current.requests.length;
  await current.request('tab-a','/api/v1/videos/a/segments?sourceVersion=1');
  expect(current.requests.length).toBe(before);
});
