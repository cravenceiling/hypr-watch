import test from 'node:test';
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
import { LanError } from '../server/lan.ts';
import { createCall } from '../server/watch_client.ts';
import type { Pairing } from '../server/state.ts';

const paired:Pairing={phone_id:'A'.repeat(22),phone_name:'Test phone',agent_id:'B'.repeat(22),token:'hwa1_'+'C'.repeat(43),spki_sha256_hex:'00'.repeat(32),host:'127.0.0.1',port:8767};

test('six parallel LAN calls respect two sockets and retry while the phone releases a slot',async t=>{
  const dir=mkdtempSync(join(tmpdir(),'hypr-lan-'));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  const key=join(dir,'phone.key'),cert=join(dir,'phone.pem');
  execFileSync('openssl',['req','-x509','-newkey','ec','-pkeyopt','ec_paramgen_curve:P-256','-nodes','-keyout',key,'-out',cert,'-days','1','-subj','/CN=Test phone'],{stdio:'pipe'});
  const pem=readFileSync(cert),pin=createHash('sha256').update(new X509Certificate(pem).publicKey.export({type:'spki',format:'der'})).digest('hex');
  let active=0,peak=0,refused=0,requests=0,discoveries=0,saved=0;
  const server=createServer({key:readFileSync(key),cert:pem},socket=>{
    socket.once('data',data=>{
      requests++;
      const path=data.toString().split(' ')[1];
      const body=JSON.stringify({path});
      socket.write('HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: '+Buffer.byteLength(body)+'\r\nConnection: close\r\n\r\n'+body);
      socket.end();
    });
  });
  server.on('connection',socket=>{
    if(active>=2) {refused++;socket.destroy();return;}
    active++;peak=Math.max(peak,active);
    // The phone releases its address slot after closing, after the client can read the reply.
    socket.once('close',()=>{setTimeout(()=>active--,15);});
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  t.after(()=>new Promise<void>(resolve=>server.close(()=>resolve())));
  const address=server.address();assert.ok(address && typeof address!=='string');
  const dependencies={mode:()=>'lan',pairing:()=>({...paired,port:address.port,spki_sha256_hex:pin}),save:()=>{saved++;},discover:async()=>{discoveries++;return [];}};
  const calls=[createCall(dependencies),createCall(dependencies)];
  const results=await Promise.all(Array.from({length:6},(_,i)=>calls[i%2]('status?call='+i)));
  assert.deepEqual(results,Array.from({length:6},(_,i)=>({path:'/api/status?call='+i})));
  assert.equal(requests,6);assert.equal(saved,6);assert.equal(peak,2);assert.equal(discoveries,0);
  assert.ok(refused>0,'the server must exercise the post-close retry');
});

test('a refused phone fails within the existing discovery bound for six parallel calls',async()=>{
  const server=createTcpServer();server.listen(0,'127.0.0.1');await once(server,'listening');
  const address=server.address();assert.ok(address && typeof address!=='string');
  await new Promise<void>(resolve=>server.close(()=>resolve()));
  let discoveries=0;
  const call=createCall({mode:()=>'lan',pairing:()=>({...paired,port:address.port}),discover:async()=>{discoveries++;await delay(2000);return [];}});
  const start=performance.now();
  const results=await Promise.allSettled(Array.from({length:6},()=>call('status')));
  assert.ok(performance.now()-start<3000,'refused connections must not add another discovery window');
  for(const result of results) {
    assert.equal(result.status,'rejected');
    if(result.status==='rejected') assert.ok(result.reason instanceof LanError && result.reason.kind==='connect' && !result.reason.requestWritten);
  }
  assert.equal(discoveries,6);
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
  assert.equal(discoveries,6);assert.equal(connections,2);
});

test('phones have separate queues and a failed request does not cancel queued calls',async()=>{
  let release:()=>void=()=>{};
  const gate=new Promise<void>(resolve=>{release=resolve;});
  let started=0;
  const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},lan:async()=>{
    const index=started++;
    await gate;
    if(index===0) throw new LanError('reply lost','request',true);
    return {body:{ok:true},spki:Buffer.alloc(32)};
  }});
  const pending=Promise.allSettled(Array.from({length:6},()=>call('status')));
  const other=createCall({mode:()=>'lan',pairing:()=>({...paired,phone_id:'D'.repeat(22)}),save:()=>{},lan:async()=>({body:{other:true},spki:Buffer.alloc(32)})});
  try {assert.deepEqual(await other('status'),{other:true});assert.equal(started,2);}
  finally {release();}
  const results=await pending;
  assert.equal(results[0].status,'rejected');
  for(const result of results.slice(1)) assert.deepEqual(result,{status:'fulfilled',value:{ok:true}});
  assert.equal(started,6);
});

test('only refused or reset connects are retried, within one connect deadline',async()=>{
  for(const code of ['ECONNREFUSED','ECONNRESET','ETIMEDOUT','EHOSTUNREACH']) {
    let attempts=0,discoveries=0;
    const call=createCall({mode:()=>'lan',pairing:()=>paired,save:()=>{},discover:async()=>{discoveries++;return [];},lan:async()=>{
      attempts++;
      if(attempts<=3) throw new LanError('connect failed','connect',false,Object.assign(new Error('connect failed'),{code}));
      return {body:{ok:true},spki:Buffer.alloc(32)};
    }});
    if(code==='ECONNREFUSED' || code==='ECONNRESET') {
      assert.deepEqual(await call('status'),{ok:true});assert.equal(attempts,4);assert.equal(discoveries,0);
    } else {
      await assert.rejects(call('status'),error=>error instanceof LanError && error.kind==='connect');
      assert.equal(attempts,1);assert.equal(discoveries,1);
    }
  }
  let attempts=0;
  const call=createCall({mode:()=>'lan',pairing:()=>paired,discover:async()=>[],lan:async(_endpoint,options)=>{
    attempts++;
    if(attempts===1) {await delay(4500);throw new LanError('reset','connect',false,Object.assign(new Error('reset'),{code:'ECONNRESET'}));}
    assert.ok(options.connectTimeout!==undefined && options.connectTimeout<600);
    await delay(options.connectTimeout??5000);
    throw new LanError('timeout','connect',false);
  }});
  const start=performance.now();
  await assert.rejects(call('status'),error=>error instanceof LanError && error.kind==='connect');
  assert.ok(performance.now()-start<6000);assert.equal(attempts,2);
});
