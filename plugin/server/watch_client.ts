import { execFileSync } from 'node:child_process';
import { join } from 'node:path';
import { z } from 'zod';
import { connection, readPairing, savePairing, stateDir, atomicWrite } from './state.ts';
import type { Pairing } from './state.ts';
import { discover } from './discovery.ts';
import type { Candidate } from './discovery.ts';
import { LanError, lanRequest } from './lan.ts';
import { noteId } from './validate.ts';
export type ApiCall=(path:string,method?:string,data?:unknown,timeout?:number)=>Promise<Record<string,unknown>>;
export { stateDir, connection } from './state.ts';

export const APP='local.hyprwatch';
let forwardedSerial:string|null=null;
export function adb(args:string[],input?:string):string {
  try { return execFileSync('adb',args,{input:input??'',stdio:['pipe','pipe','pipe'],encoding:'utf8',timeout:12000}).trim(); }
  catch { throw new Error('Connect the phone by USB with debugging authorized, then retry.'); }
}
export function usbAvailable():boolean {try {return adb(['get-state'])==='device';} catch {return false;}}
// exec-out drops the exit status, so a refused run-as or content command comes back as error text of any length,
// such as "run-as: package not debuggable: local.hyprwatch". Only the token's own alphabet counts as a token.
const TOKEN=/^[\w-]{32,}$/;
const NO_TOKEN='Open Hypr Watch on the phone first.';
const CONTENT_REFUSED='The phone did not hand over the Hypr Watch API token over USB. Install the current Hypr Watch build. On Xiaomi phones, also turn on the second USB debugging switch in Developer options, then retry.';
// Debuggable installs from before AdbProvider allow only run-as; newer ones refuse it at once and answer `adb shell content`.
export function connectUsb(run=adb):string {
  run(['forward','tcp:8766','tcp:8766']);
  forwardedSerial=process.env.ANDROID_SERIAL??'';
  let runAs='';
  try {runAs=run(['exec-out','run-as',APP,'cat','files/api-token']);} catch {}
  let token=runAs;
  if (!TOKEN.test(token)) {
    token=run(['exec-out','content','read','--uri',`content://${APP}.adb/api-token`]);
    // cat's error: a debuggable install that has no token yet; the provider's: a newer one that has none yet.
    if (!TOKEN.test(token)) throw new Error(runAs.startsWith('cat:') || token.includes('Open Hypr Watch first')?NO_TOKEN:CONTENT_REFUSED);
  }
  atomicWrite(join(stateDir(),'connection.json'),{url:'http://127.0.0.1:8766',token});return token;
}
export const usbCall:ApiCall=async(path,method='GET',data,timeout=40)=>{
  const cfg=connection();
  for(let attempt=0;;attempt++) {
    const serial=process.env.ANDROID_SERIAL??'';
    let retry=attempt===0;
    if(forwardedSerial!==serial) {
      try { execFileSync('adb',['forward','tcp:8766','tcp:8766'],{stdio:'pipe',timeout:5000});forwardedSerial=serial; }
      catch {forwardedSerial=null;retry=false;}
    }
    let response:Response;
    try { response=await fetch(cfg.url+'/api/'+path,{method,body:data==null?undefined:JSON.stringify(data),headers:{Authorization:'Bearer '+cfg.token,'Content-Type':'application/json'},signal:AbortSignal.timeout(timeout*1000),redirect:'error'}); }
    catch(error) {
      const code=error instanceof Error && error.cause && typeof error.cause==='object' && 'code' in error.cause?error.cause.code:undefined;
      if(code==='ECONNREFUSED' || code==='ECONNRESET' || code==='UND_ERR_SOCKET') forwardedSerial=null;
      // A lost reply may have applied a write; only a refused connection is safe to retry.
      if(code==='ECONNREFUSED' && retry) continue;
      throw new Error('Phone API unavailable. Open Hypr Watch and run hypr-watch usb again.');
    }
    const payload=z.record(z.string(),z.unknown()).parse(await response.json());
    // Another process may have pointed the port at its own phone. The phone answers 401 before any route runs, so retrying is safe.
    if(response.status===401 && retry) {forwardedSerial=null;continue;}
    if (!response.ok) throw new Error(typeof payload.error==='string'?payload.error:`HTTP ${response.status}`);
    return payload;
  }
};
export type TransportDependencies={pairing:()=>Pairing|null;save:(pairing:Pairing)=>void;discover:typeof discover;lan:typeof lanRequest;usb:ApiCall;usbAvailable:()=>boolean;mode:()=>string};
// Keyed by phone address: the phone allows two sockets per computer address.
const lanQueues=new Map<string,{active:number;waiting:((error?:LanError)=>void)[]}>();
const OUTAGE_CODES=['ECONNREFUSED','ETIMEDOUT','EHOSTUNREACH','EHOSTDOWN','ENETUNREACH'];
export function createCall(overrides:Partial<TransportDependencies>={}):ApiCall {
  const deps={pairing:readPairing,save:savePairing,discover,lan:lanRequest,usb:usbCall,usbAvailable,mode:()=>process.env.HYPR_WATCH_TRANSPORT??'auto',...overrides};
  // Still try the saved address on every call; only repeat a failed search after 30 seconds.
  let missed:{phone_id:string;at:number}|undefined;
  return async(path,method='GET',data,timeout=40)=>{
    if(path.startsWith('notes/')) noteId.parse(path.slice('notes/'.length));
    const mode=deps.mode();
    if (!['auto','lan','usb'].includes(mode)) throw new Error('HYPR_WATCH_TRANSPORT must be auto, lan, or usb.');
    if (mode==='usb') return deps.usb(path,method,data,timeout);
    const paired=deps.pairing();
    if (!paired) { if (mode==='lan') throw new Error('No phone is paired. Run `npx hypr-watch setup` first.');return deps.usb(path,method,data,timeout); }
    // One reset budget per call, so discovery returning the same resetting address does not wait through it again.
    const deadline=performance.now()+5000;
    const request=async(record:Pairing)=> {
      const key=record.host+':'+record.port;
      let queue=lanQueues.get(key);
      if(!queue) {queue={active:0,waiting:[]};lanQueues.set(key,queue);}
      if(queue.active>=2) await new Promise<void>((resolve,reject)=>{
        const wake=(error?:LanError)=>{clearTimeout(timer);if(error) reject(error);else resolve();};
        // A stalled request holds its slot for the whole request timeout, so after five seconds a waiter connects as it would unqueued.
        // This equals the connect timeout of the calls ahead, whose timers are older, so a connect outage releases the queue first.
        const timer=setTimeout(()=>{queue.waiting.splice(queue.waiting.indexOf(wake),1);queue.active++;resolve();},5000);
        queue.waiting.push(wake);
      });
      else queue.active++;
      try {
        let reset:LanError|undefined,connectTimeout:number|undefined;
        for(let attempt=0;;attempt++) {
          try {
            connectTimeout=reset?deadline-performance.now():undefined;
            const result=await deps.lan(record,{path:'/api/'+path,method,data,timeout,pin:paired.spki_sha256_hex,token:paired.token,connectTimeout});
            missed=undefined;deps.save({...record,last_success_at:new Date().toISOString()});return result.body;
          } catch(error) {
            // A retry the budget cut short times out because the phone stayed busy, not because it went away.
            if(reset && connectTimeout!==undefined && connectTimeout<1000 && error instanceof LanError && error.kind==='connect' && errorCode(error)==='ETIMEDOUT') throw reset;
            const gap=Math.min(25*2**attempt,200);
            // A reset means the phone is up but holds this computer's two slots, possibly for another plugin process.
            // A retry needs time for a TLS handshake, so a reset with under 250 ms of budget left is final.
            if(!(error instanceof LanError) || error.kind!=='connect' || error.requestWritten || errorCode(error)!=='ECONNRESET' || performance.now()+gap+250>deadline) throw error;
            reset=error;
            await new Promise(resolve=>setTimeout(resolve,gap));
          }
        }
      } catch(error) {
        // An outage must not make queued calls wait through separate connect timeouts.
        if(error instanceof LanError && error.kind==='connect' && !error.requestWritten && OUTAGE_CODES.includes(errorCode(error)??'')) for(const wake of queue.waiting.splice(0)) wake(error);
        throw error;
      } finally {
        queue.active--;
        while(queue.active<2 && queue.waiting.length) {queue.active++;queue.waiting.shift()?.();}
        if(queue.active===0) lanQueues.delete(key);
      }
    };
    try { return await request(paired); }
    catch(error) {
      if (!(error instanceof LanError) || error.kind!=='connect' || error.requestWritten) throw error;
      const since=missed?.phone_id===paired.phone_id?performance.now()-missed.at:Infinity;
      let candidates:Candidate[]=[];
      if(since>=30000) {
        try { candidates=await deps.discover(2000,paired.phone_id); } catch {}
        if(!candidates.some(c=>c.phone_id===paired.phone_id)) missed={phone_id:paired.phone_id,at:performance.now()};
      }
      for(const found of candidates.filter(c=>c.phone_id===paired.phone_id)) {
        const updated={...paired,host:found.host,port:found.port};
        try { return await request(updated); }
        catch(retry) { if (!(retry instanceof LanError) || retry.kind!=='connect' || retry.requestWritten) throw retry; }
      }
      if(mode==='lan' || !deps.usbAvailable()) {
        const searched=since<30000?` The last Wi-Fi search, ${Math.round(since/1000)} s ago, did not find it; the next one runs in ${Math.ceil((30000-since)/1000)} s.`:'';
        throw new LanError(`The paired phone ${paired.phone_name} is unreachable on Wi-Fi.${searched} Check that it is on the same network and Allow agents on Wi-Fi is enabled.`,'connect',false);
      }
      return deps.usb(path,method,data,timeout);
    }
  };
}
function errorCode(error:LanError):string|undefined {return error.cause instanceof Error && 'code' in error.cause && typeof error.cause.code==='string'?error.cause.code:undefined;}
export const call=createCall();
