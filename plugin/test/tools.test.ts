import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, mkdtempSync, writeFileSync, symlinkSync, openSync, ftruncateSync, closeSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import fs from 'node:fs';
import { syncBuiltinESMExports } from 'node:module';
import { z } from 'zod';
import { createTools } from '../server/tools.ts';
import { definitions } from '../server/tool-definitions.ts';
import { round,clockStats } from '../server/insights.ts';
import { dateRange,date,iso } from '../server/validate.ts';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createServer,page } from '../server/main.ts';

const caseSchema=z.object({tool:z.string(),arguments:z.record(z.string(),z.unknown()),today:z.string(),calls:z.array(z.object({path:z.string(),method:z.string(),data:z.unknown(),result:z.record(z.string(),z.unknown()).optional(),error:z.string().optional()})),result:z.unknown().optional(),error:z.string().optional()});
const cases=z.array(caseSchema).parse(JSON.parse(readFileSync(new URL('./tool-cases.json',import.meta.url),'utf8')));
const handoff={takeOver:async()=>({}),release:async()=>({})};
for(const [index,c] of cases.entries()) {
  // JSON cannot distinguish Python's 360.0 from 360; MCP integers accept both spellings.
  if(c.tool==='health_sleep_analysis' && c.arguments.short_night_minutes===360 && c.error) continue;
  test(`Python parity ${index+1} ${c.tool}`,async()=>{
    let count=0;
    const tools=createTools(async(path,method='GET',data)=>{
      const expected=c.calls[count++];assert.ok(expected,'unexpected phone request');
      assert.deepEqual({path,method,data:data??null},{path:expected.path,method:expected.method,data:expected.data});
      if(expected.error) throw new Error(expected.error);
      return structuredClone(expected.result??{});
    },handoff,()=>c.today);
    if(c.error) await assert.rejects(tools[c.tool](c.arguments),{message:c.error});
    else assert.deepEqual(await tools[c.tool](c.arguments),c.result);
    assert.equal(count,c.calls.length);
  });
}
test('all 50 tool names, descriptions, annotations, arguments and defaults match Python',()=>{
  const original=z.array(z.object({name:z.string(),description:z.string(),kind:z.string(),args:z.array(z.object({name:z.string(),required:z.boolean(),default:z.unknown().optional()}))})).parse(JSON.parse(readFileSync(new URL('./tool-metadata.json',import.meta.url),'utf8')));
  assert.equal(definitions.length,54);
  for(const [index,d] of definitions.slice(0,original.length).entries()) {
    const old=original[index];assert.equal(d.name,old.name);assert.equal(d.description,old.description);
    assert.deepEqual(d.annotations,{readOnlyHint:old.kind==='READ',destructiveHint:old.kind==='DELETE',openWorldHint:false});
    assert.deepEqual(Object.keys(d.inputSchema.shape),old.args.map(a=>a.name));
    for(const a of old.args) {
      const shape:Record<string,z.ZodType>=d.inputSchema.shape;const schema=shape[a.name];assert.ok(schema);
      assert.equal(schema.safeParse(undefined).success,!a.required);
      if(!a.required) assert.deepEqual(schema.parse(undefined),a.default);
    }
  }
});
test('catalog tools validate paging and IDs and call the catalog routes',async()=>{
  const calls:unknown[][]=[];
  const tools=createTools(async(...args)=>{calls.push(args);return {ok:true};},handoff);
  await tools.browse_watch_faces({});await tools.browse_watch_faces({page:2,size:12});
  await tools.get_catalog_watch_face({face_id:'123'});await tools.install_catalog_watch_face({face_id:'123'});
  assert.deepEqual(calls,[['watch-faces/catalog?page=1&size=20'],['watch-faces/catalog?page=2&size=12'],['watch-faces/catalog/123'],['watch-faces/catalog/123/install','POST',{}]]);
  for(const page of [0,1.5,'2',1001]) await assert.rejects(tools.browse_watch_faces({page}),/page must/);
  for(const size of [0,41,'12']) await assert.rejects(tools.browse_watch_faces({size}),/size must/);
  for(const name of ['get_catalog_watch_face','install_catalog_watch_face']) await assert.rejects(tools[name]({face_id:'../status'}),/face_id must/);
  assert.equal(calls.length,4);
});
test('rounding matches Python for ties, binary floats, negative values and midnight',()=>{
  for(const [value,digits,expected] of [[2.5,0,2],[3.5,0,4],[-2.5,0,-2],[2.675,2,2.67],[0.15,1,0.1],[0.25,1,0.2],[1.25,1,1.2],[-1.25,1,-1.2],[123.455,2,123.45]]) assert.equal(round(value,digits),expected);
  assert.deepEqual(clockStats([1420,20]),{avg:'00:00',std_dev_minutes:20,earliest:'23:40',latest:'00:20'});
  assert.equal(dateRange('2024-02-29','2025-04-03'),'from=2024-02-29&to=2025-04-03');
  assert.throws(()=>dateRange('2024-02-29','2025-04-04'),/400 days/);
  assert.equal(iso(date('date','2024-03-01')-1),'2024-02-29');
  assert.throws(()=>date('date','2026-02-30'),/valid date/);
});
test('notes and watch tool routes retain defaults, omitted fields and handoff results',async()=>{
  const calls:unknown[][]=[];
  const tools=createTools(async(path,method='GET',data)=>{calls.push([path,method,data??null]);return path==='notes' && method==='GET'?{notes:[]}:{ok:true};},{takeOver:async()=>({connected:true}),release:async()=>({released:true})});
  await tools.list_notes({});await tools.create_note({title:'Example'});await tools.create_note({title:'Example',body:'Body',watch_title:'Short',send_to_watch:true});
  await tools.update_note({note_id:'42',done:false,body:'',title:null,send_to_watch:false});await tools.delete_note({note_id:'42'});
  await tools.read_watch_reminders({});await tools.sync_watch({});
  assert.deepEqual(await tools.connect_watch({}),{connected:true});assert.deepEqual(await tools.disconnect_watch({}),{released:true});
  assert.deepEqual(calls,[['notes','GET',null],['notes','POST',{title:'Example',body:'',watch_enabled:false}],['notes','POST',{title:'Example',body:'Body',watch_title:'Short',watch_enabled:true}],['notes/42','PATCH',{body:'',done:false,watch_enabled:false}],['notes/42','DELETE',{}],['watch/reminders','GET',null],['sync','POST',{}]]);
});
test('list_notes returns one page in phone order with total, has_more and a case-insensitive search',async()=>{
  const all=Array.from({length:120},(_,i)=>({id:`note-${i}`,title:`Note ${i}`,body:'',watch_title:'',done:i>=100,watch_enabled:false,watch_fingerprint:null,watch_state:'not_sent',updated_at:2000-i,watch_id:null}));
  all[7].body='Buy MILK and rice';all[33].title='Oat milk brands';all[90].watch_title='Milk run';all[50].id='milk-50';all[51].watch_state='milk';
  const calls:unknown[][]=[];
  const tools=createTools(async(...args)=>{calls.push(args);return {notes:structuredClone(all)};},handoff);
  const first=await tools.list_notes({});
  assert.deepEqual(Object.keys(first),['total','has_more','next_offset','more','notes']);
  assert.deepEqual(first,{total:120,has_more:true,next_offset:50,more:'Showing notes 1 to 50 of 120. Call list_notes with offset 50 for the next page.',notes:all.slice(0,50)});
  assert.deepEqual(await tools.list_notes({offset:50}),{total:120,has_more:true,next_offset:100,more:'Showing notes 51 to 100 of 120. Call list_notes with offset 100 for the next page.',notes:all.slice(50,100)});
  assert.deepEqual(await tools.list_notes({offset:100}),{total:120,has_more:false,next_offset:null,notes:all.slice(100)});
  assert.deepEqual(await tools.list_notes({offset:120}),{total:120,has_more:false,next_offset:null,notes:[]});
  assert.deepEqual(await tools.list_notes({limit:200}),{total:120,has_more:false,next_offset:null,notes:all});
  assert.deepEqual(await tools.list_notes({query:'',limit:1}),{total:120,has_more:true,next_offset:1,more:'Showing notes 1 to 1 of 120. Call list_notes with offset 1 for the next page.',notes:[all[0]]});
  assert.deepEqual(await tools.list_notes({query:'mIlK'}),{total:3,has_more:false,next_offset:null,notes:[all[7],all[33],all[90]]});
  assert.deepEqual(await tools.list_notes({query:'milk',limit:2}),{total:3,has_more:true,next_offset:2,more:'Showing notes 1 to 2 of 3. Call list_notes with offset 2 and the same query for the next page.',notes:[all[7],all[33]]});
  assert.deepEqual(await tools.list_notes({query:'milk',limit:2,offset:2}),{total:3,has_more:false,next_offset:null,notes:[all[90]]});
  assert.deepEqual(await tools.list_notes({query:'zanzibar'}),{total:0,has_more:false,next_offset:null,notes:[]});
  assert.deepEqual(calls,Array.from({length:10},()=>['notes']));
});
test('list_notes ends a page before its reply text passes 40,000 characters but always returns at least one note',async()=>{
  const big=Array.from({length:10},(_,i)=>({id:`big-${i}`,title:`Big ${i}`,body:'x'.repeat(9000),watch_title:'',done:false,watch_enabled:false,watch_fingerprint:null,watch_state:'not_sent',updated_at:10-i,watch_id:null}));
  const tools=createTools(async()=>({notes:structuredClone(big)}),handoff),text=(value:unknown)=>JSON.stringify(value,null,2).length;
  const first=await tools.list_notes({});
  assert.deepEqual(first,{total:10,has_more:true,next_offset:4,more:'Showing notes 1 to 4 of 10. The page stopped at 40,000 characters before reaching limit 50. Call list_notes with offset 4 for the next page.',notes:big.slice(0,4)});
  assert.equal(text(first),37285);
  assert.equal(text({...first,next_offset:5,more:'Showing notes 1 to 5 of 10. The page stopped at 40,000 characters before reaching limit 50. Call list_notes with offset 5 for the next page.',notes:big.slice(0,5)}),46549);
  assert.deepEqual(await tools.list_notes({offset:4,query:'big'}),{total:10,has_more:true,next_offset:8,more:'Showing notes 5 to 8 of 10. The page stopped at 40,000 characters before reaching limit 50. Call list_notes with offset 8 and the same query for the next page.',notes:big.slice(4,8)});
  assert.deepEqual(await tools.list_notes({offset:8}),{total:10,has_more:false,next_offset:null,notes:big.slice(8)});
  assert.deepEqual(await tools.list_notes({limit:3}),{total:10,has_more:true,next_offset:3,more:'Showing notes 1 to 3 of 10. Call list_notes with offset 3 for the next page.',notes:big.slice(0,3)});
  const huge=[{id:'huge',title:'Huge',body:'y'.repeat(50000)},{id:'small',title:'Small',body:''}];
  const one=createTools(async()=>({notes:structuredClone(huge)}),handoff);
  assert.deepEqual(await one.list_notes({}),{total:2,has_more:true,next_offset:1,more:'Showing notes 1 to 1 of 2. The page stopped at 40,000 characters before reaching limit 50. Call list_notes with offset 1 for the next page.',notes:[huge[0]]});
  assert.deepEqual(await one.list_notes({offset:1}),{total:2,has_more:false,next_offset:null,notes:[huge[1]]});
  assert.deepEqual(await one.list_notes({limit:1}),{total:2,has_more:true,next_offset:1,more:'Showing notes 1 to 1 of 2. Call list_notes with offset 1 for the next page.',notes:[huge[0]]});
});
test('list_notes search ignores accents, compatibility forms and blank queries, and needs every word',async()=>{
  const notes=[{id:'a',title:'Café list',body:'',watch_title:''},{id:'b',title:'Shopping: list',body:'',watch_title:''},{id:'c',title:'Shopping',body:'eggs',watch_title:''},
    {id:'d',title:'ﬁle cabinet',body:'',watch_title:''},{id:'e',title:'Errands',body:'Shopping',watch_title:'List'},{id:'f',title:'ＭＩＬＫ',body:'',watch_title:''},
    {id:'g',title:'かっこう',body:'',watch_title:''},{id:'h',title:'がっこう',body:'',watch_title:''},{id:'i',title:'कि',body:'',watch_title:''}];
  const tools=createTools(async()=>({notes:structuredClone(notes)}),handoff);
  const ids=async(query:unknown)=>{const result=await tools.list_notes({query});assert.ok(Array.isArray(result.notes));return [result.total,result.notes.map(n=>z.object({id:z.string()}).parse(n).id)];};
  assert.deepEqual(await ids('cafe'),[1,['a']]);
  assert.deepEqual(await ids('CAFÉ'),[1,['a']]);
  assert.deepEqual(await ids('cafe\u0301'),[1,['a']]);
  assert.deepEqual(await ids('file'),[1,['d']]);
  assert.deepEqual(await ids('milk'),[1,['f']]);
  assert.deepEqual(await ids('ｍｉｌｋ'),[1,['f']]);
  assert.deepEqual(await ids('shopping list'),[2,['b','e']]);
  assert.deepEqual(await ids('  shopping   eggs '),[1,['c']]);
  assert.deepEqual(await ids('shopping milk'),[0,[]]);
  assert.deepEqual(await ids('かっこう'),[1,['g']]);
  assert.deepEqual(await ids('がっこう'),[1,['h']]);
  assert.deepEqual(await ids('か\u3099っこう'),[1,['h']]);
  assert.deepEqual(await ids('कि'),[1,['i']]);
  assert.deepEqual(await ids('का'),[0,[]]);
  assert.deepEqual(await ids('   '),[9,['a','b','c','d','e','f','g','h','i']]);
  assert.deepEqual(await ids(null),[9,['a','b','c','d','e','f','g','h','i']]);
});
test('list_notes schema and handler reject bad paging and query arguments before calling the phone',async()=>{
  const definition=definitions.find(d=>d.name==='list_notes');assert.ok(definition);
  assert.deepEqual(definition.inputSchema.parse({}),{query:null,limit:50,offset:0});
  assert.deepEqual(definition.inputSchema.parse({query:'milk',limit:200,offset:7}),{query:'milk',limit:200,offset:7});
  const tools=createTools(async()=>assert.fail('invalid arguments must not call the phone'),handoff);
  const bad:[Record<string,unknown>,RegExp][]=[[{limit:0},/limit must be an integer from 1 to 200/],[{limit:201},/limit must/],[{limit:1.5},/limit must/],[{limit:'5'},/limit must/],
    [{offset:-1},/offset must be an integer of 0 or more/],[{offset:0.5},/offset must/],[{offset:'1'},/offset must/],[{query:5},/query must be text/]];
  for(const [args,message] of bad) {
    assert.equal(definition.inputSchema.safeParse(args).success,false);
    await assert.rejects(tools.list_notes(args),message);
  }
});
test('MCP list_notes rejects a page above 200 and puts total first in the reply text',async()=>{
  const [a,b]=InMemoryTransport.createLinkedPair();
  const notes=Array.from({length:3},(_,i)=>({id:`note-${i}`,title:`Note ${i}`,body:'',watch_title:''}));
  const server=createServer(createTools(async()=>({notes}),handoff)),client=new Client({name:'test',version:'1'});
  try {
    await server.connect(a);await client.connect(b);
    const result=await client.callTool({name:'list_notes',arguments:{limit:1}});
    const expected={total:3,has_more:true,next_offset:1,more:'Showing notes 1 to 1 of 3. Call list_notes with offset 1 for the next page.',notes:[notes[0]]};
    assert.deepEqual(result.structuredContent,expected);
    const text=z.array(z.object({type:z.literal('text'),text:z.string()})).parse(result.content)[0].text;
    assert.deepEqual(JSON.parse(text),expected);assert.ok(text.indexOf('"total"')<text.indexOf('"notes"'));
    const tooMany=await client.callTool({name:'list_notes',arguments:{limit:201}});assert.equal(tooMany.isError,true);
  } finally {await client.close();await server.close();}
});
test('Python full-match validation rejects trailing newlines before calling the phone',async()=>{
  const tools=createTools(async()=>{assert.fail('invalid inputs must not call the phone');},handoff);
  await assert.rejects(tools.create_alarm({time:'07:30\n'}),/time must be a time/);
  await assert.rejects(tools.delete_alarm({alarm_id:'42\n'}),/alarm_id must be/);
  await assert.rejects(tools.set_watch_face({face_id:'42\n'}),/face_id must be/);
});
test('note argument schemas and handlers reject invalid IDs before calling the phone',async()=>{
  const tools=createTools(async()=>assert.fail('invalid note IDs must not call the phone'),handoff);
  for(const tool of ['update_note','delete_note']) {
    const definition=definitions.find(d=>d.name===tool);assert.ok(definition);
    for(const note_id of ['', '42\n', 'a b', '../status', 'id?x=1', 'id#fragment']) {
      const result=definition.inputSchema.safeParse({note_id});assert.equal(result.success,false);
      if(!result.success) assert.match(result.error.message,/note_id must/);
      await assert.rejects(tools[tool]({note_id}),/note_id must/);
    }
    assert.equal(definition.inputSchema.safeParse({note_id:'f740d331-8c60-47d5-a83f-e0efcf36592e'}).success,true);
  }
});
test('face files support uppercase, symlinks and bounded reads with validation before API',async()=>{
  const dir=mkdtempSync(join(tmpdir(),'hypr-face-'));
  const calls:unknown[]=[];
  const tools=createTools(async(...args)=>{calls.push(args);return {ok:true};},handoff);
  try {
    const content=Buffer.from([0x5a,0xa5,1,2,3]),file=join(dir,'Custom.BIN');writeFileSync(file,content);symlinkSync(file,join(dir,'link.bin'));
    for(const path of [file,join(dir,'link.bin')]) assert.deepEqual(await tools.install_watch_face({path}),{ok:true});
    assert.deepEqual(calls[0],['watch-faces/upload','POST',{data:content.toString('base64')}]);
    const text=join(dir,'face.txt');writeFileSync(text,content);symlinkSync(text,join(dir,'disguised.bin'));
    const huge=join(dir,'huge.bin');writeFileSync(huge,content);const fd=openSync(huge,'r+');ftruncateSync(fd,50000000);closeSync(fd);
    writeFileSync(join(dir,'bad.bin'),'PK');
    for(const [path,message] of [[join(dir,'missing.bin'),'does not exist'],[text,'must end in'],[join(dir,'disguised.bin'),'must end in'],[huge,'limited to 6000000'],[join(dir,'bad.bin'),'does not start with 5A A5']]) await assert.rejects(tools.install_watch_face({path}),new RegExp(message));
    const sizes:number[]=[],read=fs.readSync;
    const spy=test.mock.method(fs,'readSync',(...args:unknown[])=>{
      if(typeof args[3]==='number') sizes.push(args[3]);
      return Reflect.apply(read,fs,args);
    });
    syncBuiltinESMExports();
    try {
      await assert.rejects(tools.install_watch_face({path:huge}),/limited to 6000000/);assert.deepEqual(sizes,[2,5999999]);sizes.length=0;
      await assert.rejects(tools.install_watch_face({path:join(dir,'bad.bin')}),/does not start with 5A A5/);assert.deepEqual(sizes,[2]);
    } finally {spy.mock.restore();syncBuiltinESMExports();}
    const priorHome=process.env.HOME;process.env.HOME=dir;
    try {await tools.install_watch_face({path:'~/Custom.BIN'});}
    finally {if(priorHome===undefined) delete process.env.HOME;else process.env.HOME=priorHome;}
    assert.equal(calls.length,3);
  } finally {rmSync(dir,{recursive:true,force:true});}
});
test('sleep dates and clock statistics use each session timezone across UTC midnight',async()=>{
  const bed_time=Date.parse('2026-01-01T17:15:00Z')/1000,wakeup_time=Date.parse('2026-01-02T00:15:00Z')/1000;
  const tools=createTools(async()=>({sessions:[{bed_time,wakeup_time,tz_offset:14*3600,total_minutes:420,finished:true},{bed_time,wakeup_time,tz_offset:-12*3600,total_minutes:360,finished:true}]}),handoff,()=> '2026-02-01');
  const result=await tools.health_sleep_analysis({start_date:'2026-01-01',end_date:'2026-01-02'});
  assert.equal(result.nights,2);
  assert.deepEqual(result.duration_minutes,{avg:390,median:390,std_dev:30,shortest:{date:'2026-01-01',minutes:360},longest:{date:'2026-01-02',minutes:420}});
  assert.deepEqual(result.bedtime_local,{avg:'06:15',std_dev_minutes:60,earliest:'05:15',latest:'07:15'});
  assert.deepEqual(result.wake_time_local,{avg:'13:15',std_dev_minutes:60,earliest:'12:15',latest:'14:15'});
  assert.equal(result.weekday_nights_minutes_avg,390);assert.equal(result.weekend_nights_minutes_avg,null);
});
test('MCP lists tools and returns compact JSON with the dict envelope and error text',async()=>{
  const [a,b]=InMemoryTransport.createLinkedPair();
  const tools=createTools(async path=>{if(path==='device/time-sync') throw new Error('Another watch operation is in progress');return {ok:true};},handoff);
  const server=createServer(tools),client=new Client({name:'test',version:'1'});
  try {
    await server.connect(a);await client.connect(b);
    const list=await client.listTools();assert.equal(list.tools.length,54);
    const result=await client.callTool({name:'watch_status',arguments:{}});
    assert.deepEqual(result.structuredContent,{ok:true});assert.deepEqual(result.content,[{type:'text',text:'{"ok":true}'}]);
    const error=await client.callTool({name:'sync_watch_time',arguments:{}});assert.equal(error.isError,true);
    assert.deepEqual(error.content,[{type:'text',text:'Error executing tool sync_watch_time: Another watch operation is in progress'}]);
  } finally {await client.close();await server.close();}
});
test('MCP compact replies preserve fixture data and whitespace inside strings',async()=>{
  const [a,b]=InMemoryTransport.createLinkedPair();
  let payload:Record<string,unknown>={};
  const server=createServer(createTools(async()=>payload,handoff)),client=new Client({name:'compact-test',version:'1'});
  try {
    await server.connect(a);await client.connect(b);await client.listTools();
    const nested={notes:[{title:'Café',body:'  two spaces\n"quoted"\t\\',done:false,revision:0}],missing:null,values:[1.5,{},[]]};
    for(const expected of [{},nested,...cases.filter(c=>!c.error).map(c=>c.result)]) {
      payload=z.record(z.string(),z.unknown()).parse(expected);
      const result=await client.callTool({name:'watch_status',arguments:{}});
      assert.notEqual(result.isError,true);assert.deepEqual(result.structuredContent,expected);
      assert.deepEqual(result.content,[{type:'text',text:JSON.stringify(expected)}]);
      const text=z.array(z.object({type:z.literal('text'),text:z.string()})).parse(result.content)[0].text;
      assert.deepEqual(JSON.parse(text),expected);
      if(expected===nested) assert.equal(text,'{"notes":[{"title":"Café","body":"  two spaces\\n\\"quoted\\"\\t\\\\","done":false,"revision":0}],"missing":null,"values":[1.5,{},[]]}');
    }
  } finally {await client.close();await server.close();}
});
test('native TypeScript entry point starts over stdio without contacting a phone',async()=>{
  const transport=new StdioClientTransport({command:process.execPath,args:[new URL('../server/main.ts',import.meta.url).pathname],stderr:'pipe'});
  const client=new Client({name:'stdio-test',version:'1'});
  try {await client.connect(transport);assert.equal((await client.listTools()).tools.length,54);}
  finally {await client.close();}
});

test('sleep detail and score tools validate dates and preserve API results',async()=>{
  const calls:string[]=[];
  const tools=createTools(async path=>{calls.push(path);return {score:88};},handoff);
  assert.deepEqual(await tools.health_sleep_night({date:'2026-01-02'}),{score:88});
  await tools.health_sleep_scores({start_date:'2026-01-01',end_date:'2026-01-07'});
  assert.deepEqual(calls,['health/sleep/night?date=2026-01-02','health/sleep/scores?from=2026-01-01&to=2026-01-07']);
  await assert.rejects(tools.health_sleep_night({date:'2026-02-30'}));
  await assert.rejects(tools.health_sleep_scores({start_date:'2026-01-07',end_date:'2026-01-01'}));
});

test('health_sleep leaves out stages and health_sleep_scores leaves out factors unless asked',async()=>{
  const sessions=[{bed_time:100,wakeup_time:200,total_minutes:470,stages:[{start:100,kind:'deep',minutes:12}]},{bed_time:300,wakeup_time:400,total_minutes:30,nap:true,stages:[]}];
  const nights=[{date:'2026-01-01',score:{total:85,band:'Excellent',factors:[{key:'deep',points:24}]},total_minutes:470},{date:'2026-01-02',score:null,total_minutes:null}];
  const calls:string[]=[];
  const tools=createTools(async path=>{calls.push(path);return path.startsWith('health/sleep/scores')?{nights:structuredClone(nights)}:{sessions:structuredClone(sessions)};},handoff);
  const range={start_date:'2026-01-01',end_date:'2026-01-02'};
  assert.deepEqual(await tools.health_sleep(range),{sessions:[{bed_time:100,wakeup_time:200,total_minutes:470},{bed_time:300,wakeup_time:400,total_minutes:30,nap:true}]});
  assert.deepEqual(await tools.health_sleep({...range,include_stages:false}),{sessions:[{bed_time:100,wakeup_time:200,total_minutes:470},{bed_time:300,wakeup_time:400,total_minutes:30,nap:true}]});
  assert.deepEqual(await tools.health_sleep({...range,include_stages:true}),{sessions});
  assert.deepEqual(await tools.health_sleep_scores(range),{nights:[{date:'2026-01-01',score:{total:85,band:'Excellent'},total_minutes:470},{date:'2026-01-02',score:null,total_minutes:null}]});
  assert.deepEqual(await tools.health_sleep_scores({...range,include_factors:true}),{nights});
  assert.deepEqual(calls,[...Array.from({length:3},()=>'health/sleep?from=2026-01-01&to=2026-01-02'),...Array.from({length:2},()=>'health/sleep/scores?from=2026-01-01&to=2026-01-02')]);
  const strict=createTools(async()=>assert.fail('invalid flags must not call the phone'),handoff);
  await assert.rejects(strict.health_sleep({...range,include_stages:'yes'}),/include_stages must be true or false/);
  await assert.rejects(strict.health_sleep_scores({...range,include_factors:1}),/include_factors must be true or false/);
  for(const [tool,flag] of [['health_sleep','include_stages'],['health_sleep_scores','include_factors']]) {
    const definition=definitions.find(d=>d.name===tool);assert.ok(definition);
    assert.deepEqual(definition.inputSchema.parse(range),{...range,[flag]:false,offset:0});
    assert.equal(definition.inputSchema.safeParse({...range,[flag]:'yes'}).success,false);
  }
});
test('health range replies over 40,000 characters come in pages that cover every item once',()=>{
  const days=Array.from({length:100},(_,i)=>({date:`d${String(i).padStart(3,'0')}`,note:'x'.repeat(1000)}));
  assert.equal(JSON.stringify({days}).length,102610);
  const first=page('health_days',{start_date:'2026-01-01',end_date:'2026-04-10'},{days});
  assert.deepEqual(Object.keys(first),['total','has_more','next_offset','more','days']);
  assert.deepEqual(first,{total:100,has_more:true,next_offset:38,more:'Showing days 1 to 38 of 100. Call health_days with the same arguments and offset 38 for the next page, or use a shorter range.',days:days.slice(0,38)});
  assert.equal(JSON.stringify(first).length,39179);
  assert.deepEqual(page('health_days',{offset:38},{days}),{total:100,has_more:true,next_offset:76,more:'Showing days 39 to 76 of 100. Call health_days with the same arguments and offset 76 for the next page, or use a shorter range.',days:days.slice(38,76)});
  assert.deepEqual(page('health_days',{offset:76},{days}),{total:100,has_more:false,next_offset:null,days:days.slice(76)});
  assert.deepEqual(page('health_days',{offset:99},{days}),{total:100,has_more:false,next_offset:null,days:[days[99]]});
  assert.deepEqual(page('health_days',{offset:100},{days}),{total:100,has_more:false,next_offset:null,days:[]});
  assert.deepEqual(page('health_days',{offset:5000},{days}),{total:100,has_more:false,next_offset:null,days:[]});
  const series={metric:'steps',bucket:15,points:Array.from({length:3000},(_,i)=>({t:1000+i,value:i}))};
  const seen:unknown[]=[];let offset=0;const offsets=[];
  for(;;) {
    const reply=page('health_series',{offset},series);assert.ok(JSON.stringify(reply).length<=40000);
    assert.equal(reply.metric,'steps');assert.equal(reply.bucket,15);assert.ok(Array.isArray(reply.points));seen.push(...reply.points);
    offsets.push(reply.next_offset);if(!reply.has_more) break;offset=z.number().parse(reply.next_offset);
  }
  assert.deepEqual(offsets,[1635,null]);assert.deepEqual(seen,series.points);
  const huge={sessions:[{bed_time:1,note:'y'.repeat(60000)},{bed_time:2}]};
  assert.deepEqual(page('health_sleep',{},huge),{total:2,has_more:true,next_offset:1,more:'Showing sessions 1 to 1 of 2. Call health_sleep with the same arguments and offset 1 for the next page, or use a shorter range.',sessions:[huge.sessions[0]]});
  assert.deepEqual(page('health_sleep',{offset:1},huge),{total:2,has_more:false,next_offset:null,sessions:[{bed_time:2}]});
  // Long numbers in the more line outgrow the 200 characters first set aside for the paging fields.
  const far={metric:'heart_rate',bucket:15,points:new Array(600000).fill({t:1,value:'x'.repeat(5660)})};
  const farPage=page('health_series',{offset:540000},far);
  assert.deepEqual({...farPage,points:z.array(z.unknown()).parse(farPage.points).length},{metric:'heart_rate',bucket:15,total:600000,has_more:true,next_offset:540006,more:'Showing points 540001 to 540006 of 600000. Call health_series with the same arguments and offset 540006 for the next page, or use a shorter range.',points:6});
  assert.equal(JSON.stringify(farPage).length,34328);
  assert.throws(()=>page('health_days',{offset:-1},{days}),/offset must be an integer of 0 or more/);
  assert.throws(()=>page('health_days',{offset:1.5},{days}),/offset must be an integer of 0 or more/);
});
test('health replies under 40,000 characters, other tools and replies without the list come back unchanged',()=>{
  const small={days:[{date:'2026-01-01',steps:9000}]},edge={days:[{date:'2026-01-01',note:'x'.repeat(39958)}]};
  assert.equal(JSON.stringify(edge).length,40000);
  assert.equal(page('health_days',{},small),small);assert.equal(page('health_days',{offset:0},edge),edge);
  const over={days:[{date:'2026-01-01',note:'x'.repeat(39959)}]};
  assert.deepEqual(page('health_days',{},over),{total:1,has_more:false,next_offset:null,days:over.days});
  assert.deepEqual(page('health_days',{offset:1},small),{total:1,has_more:false,next_offset:null,days:[]});
  const big={notes:Array.from({length:100},()=>({body:'x'.repeat(1000)}))};
  assert.equal(page('list_notes',{offset:3},big),big);
  for(const name of ['health_sleep','health_samples','health_workouts','health_sleep_scores','health_series']) assert.deepEqual(page(name,{offset:2},{}),{});
});
test('MCP health tools page large replies, reject a negative offset and leave small replies as before',async()=>{
  const [a,b]=InMemoryTransport.createLinkedPair();
  const sessions=Array.from({length:60},(_,i)=>({bed_time:i,stages:Array.from({length:40},(_,k)=>({start:k,kind:'light',minutes:12}))}));
  const server=createServer(createTools(async path=>path.startsWith('health/workouts')?{workouts:[{sport:'walking'}]}:{sessions:structuredClone(sessions)},handoff)),client=new Client({name:'test',version:'1'});
  const body=(result:unknown)=>z.object({content:z.array(z.object({type:z.literal('text'),text:z.string()}))}).parse(result).content[0].text;
  try {
    await server.connect(a);await client.connect(b);const range={start_date:'2026-01-01',end_date:'2026-03-01'};
    const small=await client.callTool({name:'health_workouts',arguments:range});
    assert.deepEqual(small.structuredContent,{workouts:[{sport:'walking'}]});assert.equal(body(small),JSON.stringify({workouts:[{sport:'walking'}]}));
    const bare=await client.callTool({name:'health_sleep',arguments:range});
    assert.deepEqual(bare.structuredContent,{sessions:sessions.map(s=>({bed_time:s.bed_time}))});
    const full=await client.callTool({name:'health_sleep',arguments:{...range,include_stages:true}});
    assert.equal(body(full).length,39956);
    assert.deepEqual(full.structuredContent,{total:60,has_more:true,next_offset:24,more:'Showing sessions 1 to 24 of 60. Call health_sleep with the same arguments and offset 24 for the next page, or use a shorter range.',sessions:sessions.slice(0,24)});
    assert.deepEqual(JSON.parse(body(full)),full.structuredContent);
    const last=await client.callTool({name:'health_sleep',arguments:{...range,include_stages:true,offset:55}});
    assert.deepEqual(last.structuredContent,{total:60,has_more:false,next_offset:null,sessions:sessions.slice(55)});
    const negative=await client.callTool({name:'health_sleep',arguments:{...range,offset:-1}});assert.equal(negative.isError,true);
  } finally {await client.close();await server.close();}
});

test('health summaries and trends preserve multi-month values, missing metrics, sleep and workouts',async()=>{
  const start=Date.parse('2024-10-03T00:00:00Z')/1000,day=86400;
  const days=Array.from({length:180},(_,i)=>({
    date:new Date((start+i*day)*1000).toISOString().slice(0,10),
    steps:i<90?1000:2000+20*(i-90),active_calories:i<90?100:200,calories:i<90?1800:2000,
    distance_m:i<90?1000:2500,standing_hours:i<90?5:i%2?null:0,resting_hr:i<90?60:null,
    avg_hr:i<90?70:75,min_hr:i<90?50:48,max_hr:i<90?120:140,avg_spo2:i<90?98:undefined,
    min_spo2:i<90?92:0,avg_stress:i<90?0:20,max_stress:i<90?40:80,sleep_minutes:i<90?360:420,
    deep_minutes:i<90?60:90,light_minutes:240,rem_minutes:i<90?60:90,awake_minutes:i<90?null:0,
    extra:'ignored',
  }));
  const sessions=days.map((d,i)=>({date:d.date,bed_time:start+i*day-(i<90?3600:7200),wakeup_time:start+i*day+18000,tz_offset:0,finished:true}));
  const workouts=days.flatMap((d,i)=>i<90
    ? i%30===0?[{date:d.date,sport:'walk',start:start+i*day,end:start+i*day+1800}]:[]
    : i%15===0?[{date:d.date,sport:i%30===0?'run':'walk',start:start+i*day,end:start+i*day+1800,active_seconds:i%30===0?1200:null}]:[]);
  const calls:string[]=[];
  const tools=createTools(async path=>{
    calls.push(path);
    const [route,query]=path.split('?'),params=new URLSearchParams(query),from=params.get('from')!,to=params.get('to')!;
    if(route==='health/days') return {days:days.filter(d=>d.date>=from&&d.date<=to)};
    if(route==='health/sleep') {
      const selected=sessions.filter(s=>s.date>=from&&s.date<=to);
      return {sessions:[...selected,{...selected[0],finished:false},{...selected[0],nap:true},{...selected[0],total_minutes:60}]};
    }
    assert.equal(route,'health/workouts');return {workouts:workouts.filter(w=>w.date>=from&&w.date<=to)};
  },handoff,()=> '2025-04-01');
  const args={start_date:'2025-01-01',end_date:'2025-03-31'};
  assert.deepEqual(await tools.health_period_summary(args),{
    period:{start:'2025-01-01',end:'2025-03-31',days:90},
    previous_period:{start:'2024-10-03',end:'2024-12-31',days:90},
    current:{days_with_data:90,steps_total:260100,steps_per_day_avg:2890,active_calories_kcal_per_day_avg:200,
      distance_km_total:225,standing_hours_per_day_avg:0,resting_hr_bpm_avg:null,avg_hr_bpm:75,min_hr_bpm:48,max_hr_bpm:140,
      stress_score_avg:20,spo2_pct_avg:null,sleep_nights:90,sleep_minutes_per_night_avg:420,
      bedtime_local_avg:'22:00',bedtime_std_dev_minutes:0,wake_time_local_avg:'05:00',
      workouts:6,workout_active_minutes_total:150,workouts_by_sport:{run:{count:3,active_minutes:60},walk:{count:3,active_minutes:90}}},
    previous:{days_with_data:90,steps_total:90000,steps_per_day_avg:1000,active_calories_kcal_per_day_avg:100,
      distance_km_total:90,standing_hours_per_day_avg:5,resting_hr_bpm_avg:60,avg_hr_bpm:70,min_hr_bpm:50,max_hr_bpm:120,
      stress_score_avg:0,spo2_pct_avg:98,sleep_nights:90,sleep_minutes_per_night_avg:360,
      bedtime_local_avg:'23:00',bedtime_std_dev_minutes:0,wake_time_local_avg:'05:00',
      workouts:3,workout_active_minutes_total:90,workouts_by_sport:{walk:{count:3,active_minutes:90}}},
    change:{days_with_data:0,steps_total:170100,steps_per_day_avg:1890,active_calories_kcal_per_day_avg:100,
      distance_km_total:135,standing_hours_per_day_avg:-5,avg_hr_bpm:5,stress_score_avg:20,sleep_nights:0,
      sleep_minutes_per_night_avg:60,bedtime_std_dev_minutes:0,workouts:3,workout_active_minutes_total:60,
      bedtime_shift_minutes:-60,wake_time_shift_minutes:0},
    notes:["resting_hr is missing; it comes from the watch's daily summary. avg_hr_bpm and min_hr_bpm come from minute readings.",
      'Unfinished sleep sessions left out: 1 in this period, 1 in the previous one.'],
  });
  assert.deepEqual(await tools.health_trend({...args,metric:'steps'}),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:90,
    mean:2890,min:{date:'2025-01-01',value:2000},max:{date:'2025-03-31',value:3780},first_half_mean:2440,second_half_mean:3340,
    slope_per_week:140,slope_standard_error_per_week:0,fitted_change:1780,direction:'up',
    weekly:[
      {week_start:'2024-12-30',mean:2040,days:5},{week_start:'2025-01-06',mean:2160,days:7},
      {week_start:'2025-01-13',mean:2300,days:7},{week_start:'2025-01-20',mean:2440,days:7},
      {week_start:'2025-01-27',mean:2580,days:7},{week_start:'2025-02-03',mean:2720,days:7},
      {week_start:'2025-02-10',mean:2860,days:7},{week_start:'2025-02-17',mean:3000,days:7},
      {week_start:'2025-02-24',mean:3140,days:7},{week_start:'2025-03-03',mean:3280,days:7},
      {week_start:'2025-03-10',mean:3420,days:7},{week_start:'2025-03-17',mean:3560,days:7},
      {week_start:'2025-03-24',mean:3700,days:7},{week_start:'2025-03-31',mean:3780,days:1},
    ],notes:[],
  });
  assert.deepEqual(calls,[
    'health/sleep?from=2025-01-01&to=2025-03-31','health/days?from=2025-01-01&to=2025-03-31',
    'health/workouts?from=2025-01-01&to=2025-03-31','health/sleep?from=2024-10-03&to=2024-12-31',
    'health/days?from=2024-10-03&to=2024-12-31','health/workouts?from=2024-10-03&to=2024-12-31',
    'health/days?from=2025-01-01&to=2025-03-31',
  ]);
});

test('health parsing still rejects malformed rows and reads fresh values on every call',async()=>{
  let days:unknown=[{date:'2025-01-01',steps:null}];
  const tools=createTools(async()=>({days}),handoff,()=> '2025-04-01');
  const args={start_date:'2025-01-01',end_date:'2025-03-31',metric:'steps'};
  assert.deepEqual(await tools.health_trend(args),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:0,
    notes:['No steps values in this range.'],
  });
  for(const invalid of [null,{},[null],[{date:'2025-01-01',steps:'10'}],[{date:'2025-01-01',avg_hr:'70'}],
    [{date:'2025-01-01',steps:NaN}],[{date:'2025-01-01',steps:Infinity}]]) {
    days=invalid;
    await assert.rejects(tools.health_trend(args),{name:'ZodError'});
  }
  for(const response of [
    {days:[],sessions:[{bed_time:'0',wakeup_time:1,tz_offset:0,finished:true}],workouts:[]},
    {days:[],sessions:[],workouts:[{sport:'run',start:0,end:'1'}]},
  ]) {
    const summary=createTools(async()=>response,handoff,()=> '2025-04-01');
    await assert.rejects(summary.health_period_summary(args),{name:'ZodError'});
  }
  days=[{date:'2025-01-01',steps:0}];
  assert.deepEqual(await tools.health_trend(args),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:1,
    mean:0,min:{date:'2025-01-01',value:0},max:{date:'2025-01-01',value:0},first_half_mean:0,second_half_mean:null,
    slope_per_week:null,slope_standard_error_per_week:null,fitted_change:null,direction:null,
    weekly:[{week_start:'2024-12-30',mean:0,days:1}],
    notes:['Only 1 days have steps; at least 7 are needed for a trend.'],
  });
});
