import test from 'node:test';
import type { TestContext } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { mkdtempSync,mkdirSync,writeFileSync,readFileSync,existsSync,rmSync,unlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

let sequence=0;
const unavailable='Phone API unavailable. Open Hypr Watch and run hypr-watch usb again.';
async function fixture(t:TestContext) {
  const dir=mkdtempSync(join(tmpdir(),'hypr-usb-')),bin=join(dir,'bin'),state=join(dir,'hypr-watch');
  mkdirSync(bin);mkdirSync(state);
  const log=join(dir,'adb.log'),ready=join(dir,'forwarded'),fail=join(dir,'fail'),token=join(dir,'token'),taken=join(dir,'taken');
  writeFileSync(token,'test-only-token-that-is-at-least-32-characters');
  writeFileSync(join(bin,'adb'),`#!${process.execPath}
const fs=require('node:fs'),path=require('node:path'),dir=path.dirname(path.dirname(process.argv[1]));
const args=process.argv.slice(2);
fs.appendFileSync(path.join(dir,'adb.log'),JSON.stringify({args,serial:process.env.ANDROID_SERIAL??null})+'\\n');
if(fs.existsSync(path.join(dir,'fail')))process.exit(1);
if(args[0]==='forward'){fs.writeFileSync(path.join(dir,'forwarded'),'ready');fs.rmSync(path.join(dir,'taken'),{force:true});}
if(args[0]==='exec-out')process.stdout.write(fs.readFileSync(path.join(dir,'token'),'utf8'));
if(args[0]==='get-state')process.stdout.write('device');
`,{mode:0o755});
  const previous={PATH:process.env.PATH,XDG_STATE_HOME:process.env.XDG_STATE_HOME,ANDROID_SERIAL:process.env.ANDROID_SERIAL};
  process.env.PATH=bin+':'+process.env.PATH;process.env.XDG_STATE_HOME=dir;process.env.ANDROID_SERIAL='first-device';
  const requests:{path:string|undefined;method:string|undefined;body:string;authorization:string|undefined}[]=[];
  const server=createServer((req,res)=>{void(async()=>{
    res.setHeader('Connection','close');
    let body='';for await(const chunk of req) body+=chunk;
    requests.push({path:req.url,method:req.method,body,authorization:req.headers.authorization});
    if(req.url==='/api/drop') {req.socket.destroy();return;}
    if(req.url==='/api/slow') {await new Promise(resolve=>setTimeout(resolve,100));}
    if(req.url==='/api/redirect') {res.writeHead(302,{Location:'/api/status'});res.end();return;}
    res.setHeader('Content-Type','application/json');
    if(existsSync(taken)) {res.writeHead(401);res.end('{"error":"Connect with your local access token"}');return;}
    if(req.url==='/api/unauthorized') {res.writeHead(401);res.end('{"error":"Wrong phone token"}');return;}
    if(req.url==='/api/error') {res.writeHead(503);res.end('{}');return;}
    if(req.url==='/api/invalid') {res.end('not json');return;}
    if(req.url==='/api/array') {res.end('[]');return;}
    res.end('{"ok":true}');
  })();});
  t.after(async()=>{
    server.closeAllConnections();if(server.listening) await new Promise<void>(resolve=>server.close(()=>resolve()));
    for(const [key,value] of Object.entries(previous)) {if(value===undefined) delete process.env[key];else process.env[key]=value;}
    rmSync(dir,{recursive:true,force:true});
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  const address=server.address();assert.ok(address && typeof address!=='string');
  const saveConnection=()=>writeFileSync(join(state,'connection.json'),JSON.stringify({url:`http://127.0.0.1:${address.port}`,token:'test-token'}));
  saveConnection();
  const client:typeof import('../server/watch_client.ts')=await import(new URL('../server/watch_client.ts',import.meta.url).href+'?test='+sequence++);
  const commands=():{args:string[];serial:string|null}[]=>existsSync(log)?readFileSync(log,'utf8').trim().split('\n').map(line=>JSON.parse(line)):[];
  return {client,commands,requests,server,port:address.port,ready,fail,token,taken,state,saveConnection};
}

test('USB forwards once across 50 calls and preserves request data',async t=>{
  const f=await fixture(t);
  for(let i=0;i<50;i++) assert.deepEqual(await f.client.usbCall('notes','POST',{title:'Example',index:i}),{ok:true});
  assert.deepEqual(f.commands(),[{args:['forward','tcp:8766','tcp:8766'],serial:'first-device'}]);
  assert.deepEqual(f.requests,Array.from({length:50},(_,index)=>({path:'/api/notes',method:'POST',body:JSON.stringify({title:'Example',index}),authorization:'Bearer test-token'})));
});

test('concurrent cold USB calls share the successful forward',async t=>{
  const f=await fixture(t);
  assert.deepEqual(await Promise.all(Array.from({length:10},()=>f.client.usbCall('status'))),Array.from({length:10},()=>({ok:true})));
  assert.equal(f.commands().length,1);assert.equal(f.requests.length,10);
});

test('explicit USB setup primes forwarding and device selection stays with adb',async t=>{
  const f=await fixture(t);
  assert.equal(f.client.connectUsb(),'test-only-token-that-is-at-least-32-characters');f.saveConnection();
  assert.deepEqual(await f.client.usbCall('status'),{ok:true});
  process.env.ANDROID_SERIAL='second-device';await f.client.usbCall('status');await f.client.usbCall('status');
  delete process.env.ANDROID_SERIAL;await f.client.usbCall('status');await f.client.usbCall('status');
  assert.deepEqual(f.commands(),[
    {args:['forward','tcp:8766','tcp:8766'],serial:'first-device'},
    {args:['exec-out','run-as','local.hyprwatch','cat','files/api-token'],serial:'first-device'},
    {args:['forward','tcp:8766','tcp:8766'],serial:'second-device'},
    {args:['forward','tcp:8766','tcp:8766'],serial:null},
  ]);
});

test('a stale forward after replug or adb restart is refreshed and the same call succeeds',async t=>{
  const f=await fixture(t),fetch=globalThis.fetch;
  t.mock.method(globalThis,'fetch',async(...args:Parameters<typeof fetch>)=>{
    if(!f.server.listening && existsSync(f.ready)) {f.server.listen(f.port,'127.0.0.1');await once(f.server,'listening');}
    return fetch(...args);
  });
  await f.client.usbCall('status');
  for(let reconnect=0;reconnect<2;reconnect++) {
    unlinkSync(f.ready);f.server.closeAllConnections();await new Promise<void>(resolve=>f.server.close(()=>resolve()));
    assert.deepEqual(await f.client.usbCall('notes','POST',{title:'After reconnect'}),{ok:true});
    await f.client.usbCall('status');
    assert.equal(f.commands().length,reconnect+2);
  }
  assert.deepEqual(f.requests.filter(req=>req.method==='POST'),Array.from({length:2},()=>({path:'/api/notes',method:'POST',body:'{"title":"After reconnect"}',authorization:'Bearer test-token'})));
});

test('a refused connection retries once then retains the existing unavailable error',async t=>{
  const f=await fixture(t);await f.client.usbCall('status');
  f.server.closeAllConnections();await new Promise<void>(resolve=>f.server.close(()=>resolve()));
  await assert.rejects(f.client.usbCall('status'),{message:unavailable});
  assert.equal(f.commands().length,2);
  await assert.rejects(f.client.usbCall('status'),{message:unavailable});
  assert.equal(f.commands().length,4);
});

test('a port taken over by another process is forwarded again on 401 and the same call succeeds',async t=>{
  const f=await fixture(t);await f.client.usbCall('status');
  writeFileSync(f.taken,'other phone');
  assert.deepEqual(await f.client.usbCall('notes','POST',{title:'After takeover'}),{ok:true});
  assert.equal(f.commands().length,2);
  assert.deepEqual(f.requests.slice(1),Array.from({length:2},()=>({path:'/api/notes',method:'POST',body:'{"title":"After takeover"}',authorization:'Bearer test-token'})));
  await f.client.usbCall('status');assert.equal(f.commands().length,2);
});

test('a persistent 401 forwards and retries once then retains the phone error',async t=>{
  const f=await fixture(t);
  await assert.rejects(f.client.usbCall('unauthorized'),{message:'Wrong phone token'});
  assert.equal(f.commands().length,2);assert.equal(f.requests.length,2);
  await assert.rejects(f.client.usbCall('unauthorized'),{message:'Wrong phone token'});
  assert.equal(f.commands().length,3);assert.equal(f.requests.length,4);
});

test('a failed forward is not followed by a retry',async t=>{
  const f=await fixture(t);writeFileSync(f.fail,'fail');writeFileSync(f.taken,'other phone');
  await assert.rejects(f.client.usbCall('status'),{message:'Connect with your local access token'});
  assert.equal(f.commands().length,1);assert.equal(f.requests.length,1);
  f.server.closeAllConnections();await new Promise<void>(resolve=>f.server.close(()=>resolve()));
  await assert.rejects(f.client.usbCall('status'),{message:unavailable});
  assert.equal(f.commands().length,2);assert.equal(f.requests.length,1);
});

test('HTTP, JSON, redirects and timeout errors do not retry or re-forward',async t=>{
  const f=await fixture(t);
  await assert.rejects(f.client.usbCall('error'),{message:'HTTP 503'});
  await assert.rejects(f.client.usbCall('invalid'),SyntaxError);
  await assert.rejects(f.client.usbCall('array'),{name:'ZodError'});
  await assert.rejects(f.client.usbCall('redirect'),{message:unavailable});
  assert.equal(f.requests.length,4);
  await assert.rejects(f.client.usbCall('slow','GET',undefined,0.01),{message:unavailable});
  assert.deepEqual(await f.client.usbCall('status'),{ok:true});
  assert.equal(f.commands().length,1);
});

test('a lost POST reply is not repeated and the next call refreshes forwarding',async t=>{
  const f=await fixture(t);
  await assert.rejects(f.client.usbCall('drop','POST',{title:'Only once'}),{message:unavailable});
  assert.deepEqual(f.requests,[{path:'/api/drop',method:'POST',body:'{"title":"Only once"}',authorization:'Bearer test-token'}]);
  assert.equal(f.commands().length,1);
  assert.deepEqual(await f.client.usbCall('status'),{ok:true});assert.equal(f.commands().length,2);
});

test('failed forwards still allow a working API and are not cached as successful',async t=>{
  const f=await fixture(t);writeFileSync(f.fail,'fail');
  assert.deepEqual(await f.client.usbCall('status'),{ok:true});
  assert.deepEqual(await f.client.usbCall('status'),{ok:true});assert.equal(f.commands().length,2);
  unlinkSync(f.fail);await f.client.usbCall('status');await f.client.usbCall('status');assert.equal(f.commands().length,3);
});

test('missing configuration and explicit setup errors preserve their messages',async t=>{
  const f=await fixture(t);unlinkSync(join(f.state,'connection.json'));
  await assert.rejects(f.client.usbCall('status'),{message:'Run hypr-watch usb first with the phone connected.'});assert.equal(f.commands().length,0);
  writeFileSync(f.fail,'fail');assert.throws(()=>f.client.connectUsb(),{message:'Connect the phone by USB with debugging authorized, then retry.'});
  // What run-as cat prints on a debuggable install that has no token yet.
  unlinkSync(f.fail);writeFileSync(f.token,'cat: files/api-token: No such file or directory');assert.throws(()=>f.client.connectUsb(),{message:'Open Hypr Watch on the phone first.'});
});
