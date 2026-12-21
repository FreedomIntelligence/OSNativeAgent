'use strict';
const $ = id => document.getElementById(id);
const manifest = window.TRACE_DATA.manifest;
const state = {run: null, session: null, view: 'timeline', events: [], generation: 0, export: null};
const labels = {user:'User · 用户指令', assistant:'Assistant', tool_call:'Tool call', tool_result:'Tool result', context:'上下文 / 唤醒', event:'运行事件'};
const names = {travel_day:'出行日', home_repair:'家庭维修', evening_errands:'晚间杂事', two_traveler_fares:'双人机票', beijing_pickup_backup:'北京接送'};
const loading = new Map();
const textOf = value => typeof value === 'string' ? value : JSON.stringify(value, null, 2);
const number = value => value == null ? '未知' : value.toLocaleString();
function el(tag, cls, text) { const n = document.createElement(tag); if (cls) n.className = cls; if (text != null) n.textContent = text; return n; }
function option(value, text) { const n = el('option', '', text); n.value = value; return n; }
function data(key) {
  if (Object.hasOwn(window.TRACE_DATA, key)) return Promise.resolve(window.TRACE_DATA[key]);
  if (!loading.has(key)) loading.set(key, new Promise((resolve,reject) => {
    const s = document.createElement('script'); s.src = `data/${key}.js`;
    s.onload = () => { s.remove(); resolve(window.TRACE_DATA[key]); };
    s.onerror = () => { s.remove(); loading.delete(key); reject(new Error('无法读取本地轨迹文件：' + key)); };
    document.head.append(s);
  }));
  return loading.get(key);
}
function folded(title, callback, open = false) {
  const d = el('details'); d.append(el('summary','',title));
  let built = false;
  const fill = () => { if (!built && d.open) { built = true; callback(d); } };
  d.addEventListener('toggle', fill); d.open = open; if (open) fill(); return d;
}
function json(value) { return el('pre','',textOf(value) ?? 'null'); }
function image(url) {
  if (typeof url !== 'string' || !/^data:image\/(png|jpeg|jpg|webp|gif);base64,/i.test(url)) return el('p','muted','图片引用（未自动请求外部地址）：' + String(url).slice(0,180));
  const img = el('img','image'); img.src = url; img.alt = '原始轨迹中的图像'; img.loading = 'lazy'; return img;
}
function body(value, parent) {
  if (value == null) { parent.append(el('p','muted','没有正文')); return; }
  if (typeof value === 'string') {
    try { const parsed = JSON.parse(value); if (typeof parsed === 'object' && parsed !== null) { parent.append(json(parsed)); return; } } catch {}
    parent.append(el('div','prose',value || '（空字符串）')); return;
  }
  if (!Array.isArray(value)) { parent.append(json(value)); return; }
  for (const part of value) {
    if (part == null || typeof part !== 'object') { body(part,parent); continue; }
    if (['text','input_text','output_text'].includes(part.type)) body(part.text,parent);
    else if (part.type === 'reasoning' || part.type === 'thinking') parent.append(folded('模型已返回的 reasoning', d => body(part.text ?? part.thinking ?? part,d)));
    else if (part.type === 'image_url') parent.append(image(part.image_url?.url));
    else if (part.type === 'input_image') parent.append(image(part.image_url));
    else if (part.type === 'image') parent.append(image(part.url ?? (part.data ? `data:${part.mimeType || part.mediaType || 'image/png'};base64,${part.data}` : part.source?.data ? `data:${part.source.media_type};base64,${part.source.data}` : part.source?.url)));
    else if (part.type === 'tool-call' || part.type === 'tool-result') {
      const block = el('div','tool-block'); block.append(el('div','block-label',`${part.type === 'tool-call' ? 'CALL' : 'RESULT'}  ${part.name || ''}  ${part.id || part.toolCallId || ''}`));
      body(part.type === 'tool-call' ? part.arguments : part.content, block); parent.append(block);
    } else parent.append(json(part));
  }
}
function rawDetails(value, title = '原始记录') { const d = folded(title, target => target.append(json(value))); d.classList.add('raw'); return d; }
function messageCard(role, content, meta = '', raw = null, name = '') {
  const card = el('article','message'); const head = el('div','message-head');
  head.append(el('span','badge ' + role,labels[role] || role), el('span','',name), el('span','',meta)); card.append(head);
  const b = el('div','message-body');
  if (role === 'context') b.append(folded('展开上下文 / 唤醒消息', d => body(content,d)));
  else body(content,b);
  if (raw != null) b.append(rawDetails(raw)); card.append(b); return card;
}
function firstText(content) { return Array.isArray(content) ? content.filter(p => p.type === 'text').map(p => p.text).filter(t => !t.startsWith('Android recorded')).join('\n') : String(content || ''); }
function switchRun() {
  state.run = manifest.runs.find(r => r.id === $('run').value); const r = state.run;
  $('title').textContent = names[r.scene] || r.scene;
  $('subtitle').textContent = `${r.model} · ${r.name}${r.evaluation_status && r.evaluation_status !== 'scored' ? ' · ' + r.evaluation_status + '（未评分）' : ''}`;
  $('stats').replaceChildren();
  for (const [value,label] of [[r.overall.passed == null ? '未评分' : `${r.overall.passed}/${r.overall.tasks}`,'任务通过'],[(r.resources.tokens_known/1e6).toFixed(3)+'M','已知 runtime token'],[number(r.tool_calls),'Tool calls'],[number(r.user_requests?.count),'User requests'],[number(r.resources.calls),'Runtime 模型调用'],[number(r.resources.usage_unknown_calls),'用量不完整']]) {
    const c = el('div','stat'); c.append(el('strong','',value), el('span','',label)); $('stats').append(c);
  }
  $('task').replaceChildren(option('','全部任务'));
  r.tasks.forEach(t => $('task').append(option(t.task_id,`${t.score == null ? '—' : t.score === 1 ? '✓' : '✗'} ${t.task_id.replace('v4_t','T')} · ${t.title}`)));
  $('component').replaceChildren(option('agent','主模型'), option('','全部组件'));
  [...new Set(r.calls.map(c => c.component))].filter(c => c && c !== 'agent').forEach(c => $('component').append(option(c,c)));
  $('call-session').replaceChildren(option('','全部 Sessions'));
  r.sessions.forEach((s,i) => $('call-session').append(option(s.id,`Session ${i+1} · ${s.id.slice(-8)}`)));
  $('provenance').replaceChildren(el('p','',`原始结果：${r.source}`),el('p','',`导出归档：${r.bundle}`),el('p','',`完整导出 ${r.coverage.logical_calls} 个逻辑调用 / ${r.coverage.http_attempts} 次 HTTP 尝试。失败尝试保留，不改变原始成绩。`),el('p','', `顶部 token 来源：${r.resource_source || 'statistics.json'}。包括主模型及 runtime 辅助组件，不含模拟用户、judge；未知用量没有补零。模型请求页的 usage 是该 HTTP 响应实际返回值。`));
  state.session = r.sessions[0]?.id; renderSessions(); loadSession();
}
function renderSessions() {
  const selectedTask = state.run.tasks.find(t => t.task_id === $('task').value);
  const sessions = state.run.sessions.filter(s => !selectedTask || selectedTask.sessions.includes(s.id));
  $('sessions').replaceChildren();
  if (!sessions.some(s => s.id === state.session)) state.session = sessions[0]?.id;
  for (const s of sessions) {
    const i = state.run.sessions.indexOf(s)+1, b = el('button','session' + (s.id === state.session ? ' active' : ''));
    b.append(el('b','',`Session ${i} · ${s.turns.filter(t => t > 0).length} 轮`),el('p','',firstText(s.first_user).slice(0,86) || '事件唤醒会话'),el('small','',s.id));
    b.onclick = () => {state.session = s.id; renderSessions(); loadSession();}; $('sessions').append(b);
  }
  if (!sessions.length) $('sessions').append(el('p','muted','这个任务没有可确认的 Session 映射。'));
}
async function loadSession() {
  const generation = ++state.generation;
  try {
    const s = state.run.sessions.find(s => s.id === state.session);
    const events = s ? await data(s.key) : [];
    if (generation !== state.generation) return;
    state.events = events;
    $('turn').replaceChildren(option('','全部轮次'));
    [...new Set(events.map(e => e.turn))].forEach(t => $('turn').append(option(String(t),t ? `第 ${t} 轮` : '启动前')));
    render();
  } catch (err) { $('content').replaceChildren(el('p','fail',err.message)); }
}
function renderTimeline() {
  const query = $('search').value.toLowerCase();
  const filtered = state.events.filter(e => (!$('turn').value || String(e.turn) === $('turn').value) && (!$('role').value || e.role === $('role').value) && (!query || `${e.name || ''} ${e.call_id || ''} ${textOf(e.content)}`.toLowerCase().includes(query)));
  state.export = filtered;
  $('notice').textContent = `${filtered.length} 条记录 · 按 Session 内 event_seq 排序。同一条用户指令的 inbox / user 日志合并显示，两个来源均保留；相同文字的独立消息不合并。一个 Session 可承接多个任务。时间保留原设备记录；完整发送上下文见“模型请求”。`;
  const target = $('content'); target.replaceChildren();
  let shown = 0, priorTurn = null;
  function more() {
    target.querySelector('.pager')?.remove();
    const frag = document.createDocumentFragment();
    for (const e of filtered.slice(shown,shown+60)) {
      if (e.turn !== priorTurn) {frag.append(el('h2','turn-heading',e.turn ? `第 ${e.turn} 轮` : '启动前')); priorTurn = e.turn;}
      const meta = `#${e.seq} · ${e.time || ''}${e.step ? ' · step '+e.step : ''}${e.origin ? ' · '+e.origin : ''}`;
      frag.append(messageCard(e.role,e.content,meta,{source:e.source,event:e.raw,related_records:e.related_records},[e.name,e.call_id].filter(Boolean).join(' · ')));
    }
    shown += 60; target.append(frag);
    if (shown < filtered.length) {const b = el('button','pager',`继续显示（还有 ${filtered.length-shown} 条）`); b.onclick=more;target.append(b);}
  }
  if (!filtered.length) target.append(el('div','empty','没有匹配的消息')); else more();
}
function requestMessage(m,index) {
  let role = m.role || m.type || 'unknown'; if (role === 'tool') role = 'tool_result';
  const card = messageCard(role,m.content,`messages[${index}]${m.tool_call_id ? ' · '+m.tool_call_id : ''}`,null,m.name || '');
  const b = card.querySelector('.message-body');
  if (m.reasoning_content) b.append(folded('请求中保留的 reasoning', d => body(m.reasoning_content,d)));
  for (const tc of m.tool_calls || []) {b.append(el('div','block-label',`CALL ${tc.function?.name || ''} · ${tc.id || ''}`));body(tc.function?.arguments,b);}
  b.append(rawDetails(m,'原始 message')); return card;
}
async function showCall(c,target) {
  const run = state.run;
  target.append(el('p','loading','读取完整请求…'));
  try {
    const record = await data(c.key); target.replaceChildren();
    const usage = record.response.usage || {};
    target.append(el('p','muted',`call_id: ${c.call_id} · attempt_id: ${c.attempt_id}`),el('p','muted',`prompt ${number(usage.prompt_tokens ?? usage.input_tokens)} · completion ${number(usage.completion_tokens ?? usage.output_tokens)} · cached ${number(usage.prompt_tokens_details?.cached_tokens ?? usage.input_tokens_details?.cached_tokens)}`));
    const messages = record.display_messages || record.request.messages || [];
    const contextLabel = record.api_format === 'responses' ? 'Responses 输入的会话视图（原始 items 见下方请求）' : '实际发送的完整上下文';
    target.append(folded(`${contextLabel} · ${messages.length} messages`, d => messages.forEach((m,i) => d.append(requestMessage(m,i)))));
    if (record.api_format === 'responses') target.append(rawDetails(record.request,'完整原始 Responses 请求（含 input / instructions / reasoning）'));
    target.append(folded(`Tools / schemas · ${(record.request.tools || []).length} 个`, d => d.append(json(record.request.tools || []))));
    target.append(folded('请求参数', d => d.append(json(Object.fromEntries(Object.entries(record.request).filter(([k]) => !['messages','tools'].includes(k)))))));
    const response = el('div','call-section'); response.append(el('h3','', '本次 Assistant 响应（服务商原始返回的解析副本）'),requestMessage(record.response.message,0)); target.append(response);
    const tcids = new Set((record.response.message.tool_calls || []).map(tc => tc.id));
    if (tcids.size && c.session_id) {
      const s = run.sessions.find(s => s.id === c.session_id);
      const evs = s ? await data(s.key) : [];
      // Responses replay keeps the native item ID after a pipe in DSH IDs.
      // Match its provider call ID, while retaining the full runtime ID in raw events.
      const matchesCall = id => typeof id === 'string' && (tcids.has(id) || (record.api_format === 'responses' && tcids.has(id.split('|')[0])));
      const feedback = evs.filter(e => e.role === 'tool_result' && (matchesCall(e.raw.data?.message?.source?.callId) || (Array.isArray(e.content) && e.content.some(p => matchesCall(p.toolCallId)))));
      const f = el('div','call-section'); f.append(el('h3','',`对应 Tool result · ${feedback.length} 条`));
      feedback.forEach(e => f.append(messageCard('tool_result',e.content,`event_seq ${e.seq} · ${e.time}`,e.raw)));
      if (!feedback.length) f.append(el('p','muted','未在 Session 日志中找到匹配 call ID 的回执；不能据此推断调用已执行。'));
      target.append(f);
    }
    target.append(rawDetails(record.archive_events,'HTTP 尝试事件 / 错误'),rawDetails({source:record.source,request_sha256:record.request_sha256,response_sha256:record.response_sha256},'来源与 SHA256'),folded('完整原始 response.body',d=>d.append(el('pre','',record.raw_response))));
    const b = el('button','','下载完整本次请求 / 响应 JSON'); b.onclick=()=>download(record,c.key+'.json');target.append(b);
  } catch (err) {target.replaceChildren(el('p','fail',err.message));}
}
function renderCalls() {
  const task = state.run.tasks.find(t => t.task_id === $('task').value);
  const calls = state.run.calls.filter(c => (!$('component').value || c.component === $('component').value) && (!$('call-session').value || c.session_id === $('call-session').value) && (!$('failed').checked || !c.ok) && (!task || (c.session_id && task.sessions.includes(c.session_id))));
  state.export = calls;
  $('notice').textContent = `${calls.length} 次 HTTP 尝试 · 这里保留失败与重试，不经过 SFT 成功样本筛选。辅助组件没有 Session ID 时不强行归属任务。展开单次调用即可查看实际发送的 system / user / assistant / tool、工具定义与响应。`;
  $('content').replaceChildren();
  calls.forEach((c,i) => {
    const d = el('details','call-card'), summary = el('summary');
    summary.append(el('strong','',`#${i+1}  ${c.component}`),el('span',c.ok ? 'ok' : 'fail',c.ok ? '完成' : '失败 / 不完整'),el('small','',c.time),el('small','',`${c.message_count} messages · ${c.session_id?.slice(-8) || '辅助组件'}`));d.append(summary);
    let ready=false;d.addEventListener('toggle',()=>{if(d.open && !ready){ready=true;const target=el('div','call-body');d.append(target);showCall(c,target);}});$('content').append(d);
  });
  if (!calls.length) $('content').append(el('div','empty','没有匹配的调用'));
}
async function renderSkills() {
  $('notice').textContent = 'Skill 全文和主提示词来自本轮冻结源码；diff 的基线是该快照的 Git HEAD，不是论文版。每一次实际进入模型的内容可以在“模型请求”中核对。';
  $('content').replaceChildren(el('p','loading','读取冻结源码…'));
  if (!manifest.skills) {$('content').replaceChildren(el('p','empty','此导出没有附带源码快照。'));return;}
  const audit = await data(manifest.skills);
  if (state.view !== 'skills') return;
  state.export = audit; $('content').replaceChildren(el('p','notice',audit.note));
  for (const f of [...audit.files].sort((a,b)=>Number(!!b.diff)-Number(!!a.diff))) {
    const d = folded(`${f.diff ? '已修改' : '未修改'} · ${f.path}`, box => {
      box.append(el('p','muted',`SHA256: ${f.sha256}`));
      if (f.diff) box.append(folded('查看修改 diff', inner=>inner.append(el('pre','',f.diff)),true));
      box.append(folded('查看运行版本全文',inner=>inner.append(el('pre','',f.text)),!f.diff));
    });d.classList.add('skill-card');$('content').append(d);
  }
}
function render() {
  document.querySelectorAll('.tabs button').forEach(b=>b.classList.toggle('active',b.dataset.view===state.view));
  $('timeline-tools').hidden=state.view!=='timeline';$('call-tools').hidden=state.view!=='calls';
  if(state.view==='timeline')renderTimeline();else if(state.view==='calls')renderCalls();else renderSkills().catch(e=>$('content').replaceChildren(el('p','fail',e.message)));
}
function download(value,name) {const url=URL.createObjectURL(new Blob([JSON.stringify(value,null,2)],{type:'application/json'}));const a=el('a');a.href=url;a.download=name;document.body.append(a);a.click();a.remove();setTimeout(()=>URL.revokeObjectURL(url),1000);}
$('run').addEventListener('change',switchRun);
$('task').addEventListener('change',()=>{renderSessions();loadSession();});
['turn','role','search'].forEach(id=>$(id).addEventListener(id==='search'?'input':'change',renderTimeline));
['component','call-session','failed'].forEach(id=>$(id).addEventListener('change',renderCalls));
document.querySelectorAll('.tabs button').forEach(b=>b.onclick=()=>{state.view=b.dataset.view;render();});
$('download').onclick=()=>download(state.export,`${state.run.model}-${state.run.scene}-${state.view}.json`);
if (!manifest?.runs?.length) {$('title').textContent='未找到轨迹';$('notice').textContent='请先使用 build_trajectory_viewer.py 生成页面及数据。';}
else {manifest.runs.forEach(r=>$('run').append(option(r.id,`${r.model} · ${names[r.scene] || r.scene}`)));switchRun();}
