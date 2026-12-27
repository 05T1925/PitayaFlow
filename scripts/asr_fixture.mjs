import http from 'node:http';
const port=Number(process.env.PF_ASR_FIXTURE_PORT);
const key=process.env.PF_ASR_API_KEY;
if(!Number.isInteger(port)||port<1024||port>65535||!key)throw new Error('fixture configuration missing');
// PF-CANCEL-02 A: a local development-only pause keeps a transcription in RUNNING long enough
// to exercise cancellation. Production ASR configuration does not use this fixture variable.
const delayMs=Number(process.env.PF_ASR_FIXTURE_DELAY_MS??0);
if(!Number.isSafeInteger(delayMs)||delayMs<0||delayMs>120000)throw new Error('fixture delay must be an integer from 0 to 120000 ms');
// PF-JOURNEY-01: the journey needs more than one question to show a ranked first screen. The
// default stays two utterances, so every existing test sees the exact same payload as before.
const turns=Math.min(12,Math.max(1,Number(process.env.PF_ASR_FIXTURE_TURNS||1)));
const utterances=[];
for(let turn=0;turn<turns;turn++){
  const base=turn*2;
  utterances.push({start:base+0.1,end:base+0.9,transcript:`合成问题 ${turn+1}：Explain topic ${turn+1}.`,speaker:0,channel:0,confidence:0.9});
  utterances.push({start:base+1.0,end:base+1.9,transcript:`合成回答 ${turn+1}：I used it for topic ${turn+1}, with a concrete result.`,speaker:1,channel:1,confidence:0.8});
}
// PF-S5-AUDIT-01 C04: default multichannel=false to match real single-device recordings; allow explicit true override.
const expectedMultichannel=process.env.PF_ASR_MULTICHANNEL==='true'?'true':'false';
const response=JSON.stringify({results:{utterances}});
http.createServer((request,res)=>{
  if(request.method==='GET'&&request.url==='/health'){res.writeHead(200,{'content-type':'text/plain'});res.end('fixture');return;}
  if(request.method!=='POST'||!request.url?.startsWith('/v1/listen?')||request.headers.authorization!==`Token ${key}`){res.writeHead(404);res.end();return;}
  const query=new URL(request.url,'http://127.0.0.1').searchParams;
  if(query.get('model')!=='nova-3'||query.get('language')!=='multi'||query.get('multichannel')!==expectedMultichannel||
      !query.getAll('language_hint').includes('zh')||!query.getAll('language_hint').includes('en')){
    res.writeHead(400,{'content-type':'text/plain'});res.end('fixture request strategy mismatch');return;
  }
  let size=0;request.on('data',chunk=>{size+=chunk.length;if(size>33*1024*1024)request.destroy();});
  request.on('end',async()=>{if(size<44){res.writeHead(400);res.end();return;}
    let clientDisconnected=false;
    res.on('close',()=>{if(!res.writableEnded)clientDisconnected=true;});
    if(delayMs>0)await new Promise(resolve=>setTimeout(resolve,delayMs));
    // Log before writing: when cancellation closes the client socket, the end callback never fires.
    process.stdout.write(`fixture_response_ready_utc=${new Date().toISOString()} delay_ms=${delayMs} client_disconnected=${clientDisconnected}\n`);
    res.writeHead(200,{'content-type':'application/json','cache-control':'no-store'});
    res.end(response);});
}).listen(port,'127.0.0.1');
