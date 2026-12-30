import test from 'node:test';
import type { TestContext } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:tls';
import { createServer as createTcpServer } from 'node:net';
import type { Socket } from 'node:net';
import { execFileSync } from 'node:child_process';
import { mkdtempSync,readFileSync,rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { X509Certificate,createHash } from 'node:crypto';
import { once } from 'node:events';
import { setTimeout as delay } from 'node:timers/promises';
import { LanError,lanRequest } from '../server/lan.ts';
import { createCall } from '../server/watch_client.ts';
import type { Pairing } from '../server/state.ts';

const paired:Pairing={phone_id:'A'.repeat(22),phone_name:'Test phone',agent_id:'B'.repeat(22),token:'hwa1_'+'C'.repeat(43),spki_sha256_hex:'00'.repeat(32),host:'127.0.0.1',port:8767};
const connectError=(code:string)=>new LanError('connect failed','connect',false,Object.assign(new Error('connect failed'),{code}));

// A TLS phone that, like AgentLan, closes any socket past two per address and frees a slot `lag` ms after a socket closes.
async function phone(t:TestContext,{lag,work}:{lag:number;work:number}) {
  const dir=mkdtempSync(join(tmpdir(),'hypr-lan-'));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  const key=join(dir,'phone.key'),cert=join(dir,'phone.pem');
  execFileSync('openssl',['req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-keyout',key,'-out',cert,'-days','1','-subj','/CN=Test phone'],{stdio:'pipe'});
  const pem=readFileSync(cert),pin=createHash('sha256').update(new X509Certificate(pem).publicKey.export({type:'spki',format:'der'})).digest('hex');
  const stats={active:0,peak:0,refused:0,requests:0};
  const server=createServer({key:readFileSync(key),cert:pem},socket=>{
    socket.once('data',data=>{
      stats.requests++;
      const body=JSON.stringify({path:data.toString().split(' ')[1]});
      setTimeout(()=>socket.end('HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: '+Buffer.byteLength(body)+'\r\nConnection: close\r\n\r\n'+body),work);
    });
  });
  server.on('connection',socket=>{
    if(stats.active>=2) {stats.refused++;socket.destroy();return;}
    stats.active++;stats.peak=Math.max(stats.peak,stats.active);
    socket.once('close',()=>{setTimeout(()=>stats.active--,lag);});
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  t.after(()=>new Promise<void>(resolve=>server.close(()=>resolve())));
  const address=server.address();assert.ok(address && typeof address!=='string');
  return {stats,pairing:{...paired,port:address.port,spki_sha256_hex:pin}};
}
const expected=(n:number)=>Array.from({length:n},(_,i)=>({path:'/api/status?call='+i}));

test('six parallel LAN calls respect two sockets and retry while the phone releases a slot',async t=>{
  const {stats,pairing}=await phone(t,{lag:15,work:0});
  let discoveries=0,saved=0;
  const dependencies={mode:()=>'lan',pairing:()=>pairing,save:()=>{saved++;},discover:async()=>{discoveries++;return [];}};
  const calls=[createCall(dependencies),createCall(dependencies)];
  assert.deepEqual(await Promise.all(Array.from({length:6},(_,i)=>calls[i%2]('status?call='+i))),expected(6));
  assert.equal(stats.requests,6);assert.equal(saved,6);assert.equal(stats.peak,2);assert.equal(discoveries,0);
  assert.ok(stats.refused>0,'the server must exercise the post-close retry');
});

test('a phone slow to free a slot still serves six parallel calls',async t=>{
  const {stats,pairing}=await phone(t,{lag:150,work:0});
  let discoveries=0;
  const call=createCall({mode:()=>'lan',pairing:()=>pairing,save:()=>{},discover:async()=>{discoveries++;return [];}});
  assert.deepEqual(await Promise.all(Array.from({length:6},(_,i)=>call('status?call='+i))),expected(6));
  assert.equal(stats.requests,6);assert.equal(stats.peak,2);assert.equal(discoveries,0);
  assert.ok(stats.refused>0,'the slow release must reset a connect');
});

test('two plugin processes share the phone without failing calls',async t=>{
  const {stats,pairing}=await phone(t,{lag:15,work:100});
  // A second module instance has its own queue, as a second plugin process would.
  const other:typeof import('../server/watch_client.ts')=await import('../server/watch_client.ts?second-process' as string);
  let discoveries=0;
  const dependencies={mode:()=>'lan',pairing:()=>pairing,save:()=>{},discover:async()=>{discoveries++;return [];}};
  const calls=[createCall(dependencies),other.createCall(dependencies)];
  assert.deepEqual(await Promise.all(Array.from({length:6},(_,i)=>calls[i%2]('status?call='+i))),expected(6));
  assert.equal(stats.requests,6);assert.equal(stats.peak,2);assert.equal(discoveries,0);
  assert.ok(stats.refused>0,'the processes must compete for slots');
});

test('a closed port fails each call once, without retries or added waiting',async()=>{
  const server=createTcpServer();server.listen(0,'127.0.0.1');await once(server,'listening');
  const address=server.address();assert.ok(address && typeof address!=='string');
  await new Promise<void>(resolve=>server.close(()=>resolve()));
  let attempts=0,discoveries=0;
  const call=createCall({mode:()=>'lan',pairing:()=>({...paired,port:address.port}),lan:(endpoint,options)=>{attempts++;return lanRequest(endpoint,options);},discover:async()=>{discoveries++;return [];}});
  const start=performance.now();
  const results=await Promise.allSettled(Array.from({length:6},()=>call('status')));
  assert.ok(performance.now()-start<1000,'a closed port must not wait out retries or queue limits');
  for(const result of results) {
    assert.equal(result.status,'rejected');
    if(result.status==='rejected') assert.ok(result.reason instanceof LanError && result.reason.kind==='connect' && !result.reason.requestWritten);
  }
  // The two calls holding slots see the closed port; it releases the four queued calls straight to discovery.
  // The remembered miss skips later searches, and how many run depends on the order simultaneous failures land.
  assert.equal(attempts,2);assert.ok(discoveries>=1,`${discoveries} discoveries`);
});

test('six stalled TLS connects share the existing five-second connect bound',async t=>{
  const sockets=new Set<Socket>();let connections=0,discoveries=0;
  const server=createTcpServer(socket=>{connections++;sockets.add(socket);socket.on('close',()=>sockets.delete(socket));});
  server.listen(0,'127.0.0.1');await once(server,'listening');
  t.after(()=>{for(const socket of sockets) socket.destroy();return new Promise<void>(resolve=>server.close(()=>resolve()));});
  const address=server.address();assert.ok(address && typeof address!=='string');
  const call=createCall({mode:()=>'lan',pairing:()=>({...paired,port:address.port}),discover:async()=>{discoveries++;return [];}});
  const start=performance.now();
  const results=await Promise.allSettled(Array.from({length:6},()=>call('status')));
  assert.ok(performance.now()-start<6000,'queued calls must not each wait five seconds to discover an outage');
  for(const result of results) assert.equal(result.status,'rejected');
  assert.ok(discoveries>=1,`${discoveries} discoveries`);assert.equal(connections,2);
});

test('waiters behind stalled requests connect after five seconds instead of waiting out the request timeout',async()=>{
  let release:()=>void=()=>{};
  const gate=new Promise<void>(resolve=>{release=resolve;});
  let started=0,discoveries=0;
  const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [];},lan:async()=>{
    // The first two requests stall on the phone, which keeps resetting further sockets.
    if(started++<2) {await gate;return {body:{ok:true},spki:Buffer.alloc(32)};}
    throw connectError('ECONNRESET');
  }});
  const start=performance.now(),settled:number[]=[];
  const pending=Array.from({length:6},()=>call('status').finally(()=>settled.push(performance.now()-start)));
  try {
    const waiters=await Promise.allSettled(pending.slice(2));
    for(const result of waiters) {
      assert.equal(result.status,'rejected');
      if(result.status==='rejected') assert.ok(result.reason instanceof LanError && result.reason.kind==='connect');
    }
    assert.ok(Math.max(...settled)>=4900 && Math.max(...settled)<6000,`waiters settled at ${settled.map(Math.round)} ms`);
    assert.equal(started,6);assert.ok(discoveries>=1,`${discoveries} discoveries`);
  } finally {release();}
  assert.deepEqual(await Promise.all(pending.slice(0,2)),[{ok:true},{ok:true}]);
});

test('addresses have separate queues and a failed request or reset does not cancel queued calls',async()=>{
  let release:()=>void=()=>{};
  const gate=new Promise<void>(resolve=>{release=resolve;});
  let started=0;
  const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>[],lan:async()=>{
    const index=started++;
    await gate;
    if(index===0) throw new LanError('reply lost','request',true);
    if(index===1) throw connectError('ECONNRESET');
    return {body:{ok:true},spki:Buffer.alloc(32)};
  }});
  const pending=Promise.allSettled(Array.from({length:6},()=>call('status')));
  // The same phone after discovery moved it to a new address.
  const other=createCall({mode:()=>'lan',pairing:()=>({...paired,port:paired.port+1}),save:()=>{},lan:async()=>({body:{other:true},spki:Buffer.alloc(32)})});
  try {assert.deepEqual(await other('status'),{other:true});assert.equal(started,2);}
  finally {release();}
  const results=await pending;
  assert.equal(results[0].status,'rejected');
  for(const result of results.slice(1)) assert.deepEqual(result,{status:'fulfilled',value:{ok:true}});
  assert.equal(started,7);
});

test('only resets are retried, with growing gaps, within one five-second budget',async()=>{
  for(const code of ['ECONNREFUSED','ETIMEDOUT','EHOSTUNREACH','EPIPE']) {
    let attempts=0,discoveries=0;
    const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [];},lan:async()=>{attempts++;throw connectError(code);}});
    await assert.rejects(call('status'),error=>error instanceof LanError && error.kind==='connect');
    assert.equal(attempts,1,code);assert.equal(discoveries,1,code);
  }
  const times:number[]=[];
  const recovering=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>assert.fail('discovery must not run'),lan:async()=>{
    times.push(performance.now());
    if(times.length<=5) throw connectError('ECONNRESET');
    return {body:{ok:true},spki:Buffer.alloc(32)};
  }});
  assert.deepEqual(await recovering('status'),{ok:true});
  const gaps=times.slice(1).map((time,i)=>time-times[i]);
  for(const [i,minimum] of [25,50,100,200,200].entries()) assert.ok(gaps[i]>=minimum-2 && gaps[i]<minimum+150,`gaps ${gaps.map(Math.round)} ms`);
  let attempts=0,discoveries=0;
  // Discovery finds the phone at the same address, as when the phone blocks this computer or rejects its route.
  const busy=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [{host:paired.host,port:paired.port,phone_id:paired.phone_id,name:'Test phone',pairing:false}];},lan:async()=>{attempts++;throw connectError('ECONNRESET');}});
  const start=performance.now();
  await assert.rejects(busy('status'),error=>error instanceof LanError && error.kind==='connect');
  const elapsed=performance.now()-start;
  assert.ok(elapsed>=4400 && elapsed<5300,`a phone that keeps resetting fails after ${Math.round(elapsed)} ms`);
  assert.ok(attempts>=20 && attempts<=29,`${attempts} attempts`);assert.equal(discoveries,1);
});

test('a reset late in the budget does not retry into a timeout or release queued calls',async()=>{
  const late={...paired,port:paired.port+1};
  let release:()=>void=()=>{};
  const gate=new Promise<void>(resolve=>{release=resolve;});
  const started:number[]=[],timeouts:(number|undefined)[]=[];
  let lateAttempts=0,discoveries=0;
  const dependencies={mode:()=>'lan',save:()=>{},discover:async()=>{discoveries++;return [];},lan:async(endpoint:{port:number},options:{connectTimeout?:number})=>{
    if(endpoint.port===late.port) {lateAttempts++;await delay(4850);throw connectError('ECONNRESET');}
    const index=started.push(performance.now())-1;timeouts.push(options.connectTimeout);
    if(index===0) {await delay(4000);throw connectError('ECONNRESET');}
    if(index===1) {await gate;return {body:{held:true},spki:Buffer.alloc(32)};}
    // The retry's own connect timeout, cut to the budget left.
    if(index===2) throw connectError('ETIMEDOUT');
    return {body:{queued:true},spki:Buffer.alloc(32)};
  }};
  const call=createCall({...dependencies,pairing:()=>paired}),lateCall=createCall({...dependencies,pairing:()=>late});
  const lateResult=assert.rejects(lateCall('status'),error=>error instanceof LanError && error.kind==='connect');
  const first=call('status').catch(error=>error),held=call('status'),queued=call('status');
  assert.ok(await first instanceof LanError);
  release();
  assert.deepEqual(await Promise.all([held,queued]),[{held:true},{queued:true}]);
  assert.ok(timeouts[2]!==undefined && timeouts[2]>=250 && timeouts[2]<1100,`retry connect timeout ${timeouts[2]} ms`);
  await lateResult;
  // The busy retry and the reset left with under 250 ms each reach discovery once; the queued call never does.
  assert.equal(lateAttempts,1);assert.equal(started.length,4);assert.equal(discoveries,2);
});

test('a retry with most of the budget left that times out releases queued calls',async()=>{
  let release:()=>void=()=>{};
  const gate=new Promise<void>(resolve=>{release=resolve;});
  const timeouts:(number|undefined)[]=[];
  let discoveries=0;
  const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [];},lan:async(_endpoint,options)=>{
    const index=timeouts.push(options.connectTimeout)-1;
    if(index===0) throw connectError('ECONNRESET');
    if(index===1) {await gate;return {body:{held:true},spki:Buffer.alloc(32)};}
    // The phone reset once, then dropped off Wi-Fi.
    if(index===2) throw connectError('ETIMEDOUT');
    return {body:{queued:true},spki:Buffer.alloc(32)};
  }});
  const start=performance.now();
  const first=call('status').catch(error=>error),held=call('status'),queued=call('status').catch(error=>error);
  try {
    assert.ok(await first instanceof LanError);assert.ok(await queued instanceof LanError);
    assert.ok(performance.now()-start<1000);
  } finally {release();}
  assert.deepEqual(await held,{held:true});
  assert.ok(timeouts[2]!==undefined && timeouts[2]>=4000,`retry connect timeout ${timeouts[2]} ms`);
  assert.equal(timeouts.length,3);assert.equal(discoveries,2);
});

test('a reset after the request went out is never retried',async()=>{
  let attempts=0,discoveries=0;
  const lost=new LanError('reply lost','request',true,Object.assign(new Error('reply lost'),{code:'ECONNRESET'}));
  const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [];},lan:async()=>{attempts++;throw lost;}});
  await assert.rejects(call('notes','POST',{text:'x'}),error=>error===lost);
  assert.equal(attempts,1);assert.equal(discoveries,0);
});
