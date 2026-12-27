#!/usr/bin/env node
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { z } from 'zod';
import { pathToFileURL } from 'node:url';
import { realpathSync,readFileSync } from 'node:fs';
import { definitions } from './tool-definitions.ts';
import { createTools } from './tools.ts';
import { call } from './watch_client.ts';
import { phone } from './phone.ts';

// Claude Code saves a tool reply over about 50,000 characters to a file and shows the model only a 2 KB preview of it.
const budget=40000,pagedKeys:Record<string,string>={health_days:'days',health_series:'points',health_sleep:'sessions',health_samples:'samples',health_workouts:'workouts',health_sleep_scores:'nights'};
const text=(value:unknown)=>JSON.stringify(value,null,2);
export function page(name:string,args:Record<string,unknown>,result:Record<string,unknown>):Record<string,unknown> {
  const key=pagedKeys[name],offset=args.offset??0;
  if(!key) return result;
  if(typeof offset!=='number' || !Number.isInteger(offset) || offset<0) throw new Error('offset must be an integer of 0 or more.');
  const all=result[key];
  if(!Array.isArray(all) || (!offset && text(result).length<=budget)) return result;
  // Items are measured nested two deep, as they sit in the reply, so indentation counts; 200 is a first guess at the paging fields.
  const {[key]:_,...rest}=result,items:unknown[]=[],nested=text([[]]).length;let size=text(rest).length+200;
  for(const item of all.slice(offset)) {size+=text([[item]]).length-nested+2;if(items.length && size>budget) break;items.push(item);}
  for(;;) {
    const next=offset+items.length,has_more=next<all.length;
    const reply={...rest,total:all.length,has_more,next_offset:has_more?next:null,
      ...(has_more && {more:`Showing ${key} ${offset+1} to ${next} of ${all.length}. Call ${name} with the same arguments and offset ${next} for the next page, or use a shorter range.`}),[key]:items};
    // The more line grows with its numbers, so the guess can fall short; the finished page is what must fit.
    if(items.length<=1 || text(reply).length<=budget) return reply;
    items.pop();
  }
}
export function createServer(tools=createTools(call,phone)):McpServer {
  const {version}=z.object({version:z.string()}).parse(JSON.parse(readFileSync(new URL('../package.json',import.meta.url),'utf8')));
  const server=new McpServer({name:'Hypr Watch',version});
  for(const definition of definitions) {
    server.registerTool(definition.name,{
      description:definition.description,annotations:definition.annotations,inputSchema:definition.inputSchema,
      outputSchema:z.object({}).catchall(z.unknown()),
    },async args=>{
      try {
        const result=page(definition.name,args,await tools[definition.name](args));
        return {content:[{type:'text',text:text(result)}],structuredContent:result};
      } catch(error) {
        return {isError:true,content:[{type:'text',text:`Error executing tool ${definition.name}: ${error instanceof Error?error.message:String(error)}`}]};
      }
    });
  }
  return server;
}
if(process.argv[1] && import.meta.url===pathToFileURL(realpathSync(process.argv[1])).href) await createServer().connect(new StdioServerTransport());
