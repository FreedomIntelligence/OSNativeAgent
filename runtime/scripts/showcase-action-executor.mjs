// Recorded-action driver using unmodified production tool implementations.
// No model provider is installed. stdin/stdout are private local orchestration.
import { Context } from '@deepseek-ai/cordis';
import { ToolRuntime } from '@deepseek-ai/dsh-tools';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';
import { createInterface } from 'node:readline';
import { randomBytes, randomInt, createHash } from 'node:crypto';
import { writeFileSync, appendFileSync, mkdirSync, readFileSync } from 'node:fs';
import { resolve, join } from 'node:path';
const out=resolve(process.argv[2]), source=resolve(process.argv[3]);
const load=async file=>import(pathToFileURL(join(source,'lib',file+'.js')).href);
const {AndroidLink}=await load('link');const {AndroidToolInvoker}=await load('invoker');
const {SessionTaskService}=await load('tasks');const {OsTools}=await load('tools');
const {AppfnBridgeService}=await load('appfn-bridge');const {CapabilityProjectionService}=await load('capabilities');
const {AndroidQuestions}=await load('questions');
const {NotificationTriage}=await load('event-triage');
process.env.SHOWCASE_SECRET=randomBytes(32).toString('hex');process.env.SHOWCASE_PAIR=String(randomInt(10000000,99999999));
const ctx=new Context(),agents=new Map();let questionProvider;
ctx.provide('systemPrompt',{tools:()=>{}});
ctx.provide('osSessions',{owns:a=>agents.get(a?.id)===a});
ctx.provide('userQuestions',{registerProvider:p=>{questionProvider=p;}});
ctx.provide('attachments',{async saveImage({data,mediaType,name}){const id=createHash('sha256').update(data).digest('hex');writeFileSync(join(out,id+'.jpg'),data);return {id,mediaType,name};}});
new ToolRuntime(ctx);
new AndroidLink(ctx,{bindHost:'127.0.0.1',port:38437,credentialEnv:'SHOWCASE_SECRET',pairingCodeEnv:'SHOWCASE_PAIR'});
new SessionTaskService(ctx,join(out,'tasks'));
new AndroidToolInvoker(ctx,{retryOnce:false});
new AppfnBridgeService(ctx,{enabled:true,serial:'emulator-5570',allowSideEffects:true});
new CapabilityProjectionService(ctx,{projection:{mode:'full'}});
new OsTools(ctx,{});new AndroidQuestions(ctx,{timeoutMs:60000});
const require=createRequire(import.meta.url);const dshRequire=createRequire(require.resolve('@deepseek-ai/dsh/package.json'));
const skill=await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill')).href);
const files=await import(pathToFileURL(dshRequire.resolve('@deepseek-ai/dsh-skill-filesystem')).href);
await ctx.plugin(skill.default);files.apply.inject=files.inject;
await ctx.plugin(files.apply,{includeDefaultRoots:false,customSkillDirs:[join(source,'skills')],watch:false});
function journal(agent,type,data){const event={seq:agent.session.events.length,type,data};agent.session.events.push(event);appendFileSync(join(out,'session-'+agent.id+'.jsonl'),JSON.stringify(event)+'\n');}
function owned(id){if(!agents.has(id))agents.set(id,{id,session:{meta:{cwd:source},events:[]}});return agents.get(id);}
const savedDecisions=readFileSync(join(out,'saved-triage.jsonl'),'utf8').trim().split('\n').map(line=>JSON.parse(line));
const notificationKey=n=>JSON.stringify([n.package,Object.fromEntries(Object.entries(n.observation).filter(([k])=>!['notification_handle','post_time'].includes(k)).sort(([a],[b])=>a.localeCompare(b)))]);
const triage=new NotificationTriage(join(out,'tasks/current/event-triage.json'),ctx.osTasks.store,ctx.osTasks.activation,async input=>{
 const ids=input.tasks.map(t=>t.task_id).sort().join(',');
 const matches=savedDecisions.filter(d=>d.raw_output && notificationKey(d.input.notification)===notificationKey(input.notification) && d.input.tasks.map(t=>t.task_id).sort().join(',')===ids);
 const outputs=[...new Set(matches.map(d=>d.raw_output))];
 if(outputs.length!==1)throw Error('Saved notification decision missing or ambiguous: '+notificationKey(input.notification));
 appendFileSync(join(out,'replayed-triage.jsonl'),JSON.stringify({notification:input.notification,source_recorded_at:matches[0].recorded_at,raw_output:outputs[0]})+'\n');
 return JSON.parse(outputs[0]).choices;
});
ctx.osAndroid.onFrame('query',async frame=>{
 const agent=owned(frame.body.session_id);
 journal(agent,'user/message',{source:{kind:'android_query'},content:[{type:'text',text:frame.body.text}]});
 await ctx.osAndroid.send('query.accepted',{request_message_id:frame.message_id,query_id:frame.body.query_id,session_id:agent.id,durable:true});
});
ctx.osAndroid.onFrame('session.event',async frame=>{
 appendFileSync(join(out,'live-events.jsonl'),JSON.stringify(frame)+'\n');
 const activation=ctx.osTasks.activation, admission=activation.inspect(frame.body);
 if(admission.skip){activation.discard(frame.body,admission);}
 else {
  const disposition=await triage.decide(frame.body,admission.taskIds);
  activation.stage(frame.body,admission.taskIds);
  activation.accepted(frame.body);
  if(disposition.skipped)activation.finished(frame.body.session_id,[frame.body.event_id],true);
 }
 const agent=agents.get(frame.body.session_id);
 if(agent)journal(agent,'user/message',{source:{kind:'android_event'},content:[{type:'text',text:JSON.stringify(frame.body)}]});
 await ctx.osAndroid.send('session.event.ack',{event_id:frame.body.event_id,session_id:frame.body.session_id,monitor_id:frame.body.monitor_id,accepted:true,durable:true});
});
ctx.osAndroid.onFrame('session.reload',frame=>appendFileSync(join(out,'reload.jsonl'),JSON.stringify(frame)+'\n'));
writeFileSync(join(out,'pairing.json'),JSON.stringify({code:process.env.SHOWCASE_PAIR}),{mode:0o600});
function respond(value){process.stdout.write('REPLAY '+JSON.stringify(value)+'\n');}
respond({ready:true});
for await (const line of createInterface({input:process.stdin})) {
 try {
  const input=JSON.parse(line);
  if(input.op==='status'){respond({connected:ctx.osAndroid.connected,catalog:ctx.osCapabilities.status(),tools:[...new Set(ctx.osCapabilities.list().map(x=>x.toolName))]});continue;}
  if(input.op==='query'){owned(input.body.session_id);respond((await ctx.osAndroid.request('client.query',input.body,['client.query.result'],{timeoutMs:30000})).body);continue;}
  if(input.op==='control'){respond((await ctx.osAndroid.request('client.control',{operation:input.operation},['client.control.result'],{timeoutMs:30000})).body);continue;}
  if(input.op==='stop'){await ctx.dispose();respond({stopped:true});process.exit(0);}
  const id=input.session;
  owned(id);
  const agent=agents.get(id),callId=input.call_id;
  journal(agent,'tool/call',{callId,name:input.name,arguments:JSON.stringify(input.arguments)});
  let value;
  if(input.name==='ask_user_question') value=await questionProvider.ask({agent,questions:input.arguments.questions,signal:new AbortController().signal});
  else if(input.name==='skill') {
   const definition=await ctx.skills.get(input.arguments.name,{cwd:source});
   if(!definition)throw Error('Skill missing: '+input.arguments.name);
   value={status:'success',definition};
  } else {
   const result=await ctx.tools.execute({name:input.name,arguments:input.arguments,callId,agent,signal:new AbortController().signal});
   value=result.value;
  }
  journal(agent,'tool/result',{callId,name:input.name,message:{role:'tool',content:[{type:'tool-result',toolCallId:callId,content:[{type:'text',text:JSON.stringify(value)}]}]}});
  respond({value});
 } catch(error){respond({error:String(error.stack||error)});}
}
await ctx.dispose();
