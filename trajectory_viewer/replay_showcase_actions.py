#!/usr/bin/env python3
"""Continuous native action replay: frozen production tools, live returns, no model.
Only the isolated replay AVD is allowed. No observer navigation during replay.
"""
import argparse,base64,datetime,hashlib,json,os,queue,shutil,subprocess,sys,threading,time
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1];sys.path.insert(0,str(ROOT/'src'))
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease
from osnativeworld.benchmark.installation import inspect_benchmark_installation
from osnativeworld.benchmark.calibration_live import CalibrationLiveTransport
from osnativeworld.benchmark.scenario_v2 import load_scenario_v2
from osnativeworld.benchmark.common_user_actor import AndroidTrustedActionChannel,UserActionDecision,UserQuestionAnswer
from osnativeworld.android_bridge import _adb_content_call
SERIAL='emulator-5570'
def main():
 p=argparse.ArgumentParser(description=__doc__);p.add_argument('--output',required=True,type=Path);p.add_argument('--cleanup-only',action='store_true');p.add_argument('--case-root',type=Path,required=True);p.add_argument('--viewer-data',type=Path,required=True);a=p.parse_args();out=a.output.resolve();out.mkdir(parents=True,exist_ok=False)
 def save(name,value): (out/name).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n')
 def adb(*args,binary=False):return subprocess.check_output(['adb','-s',SERIAL,*args],text=not binary,timeout=60)
 assert adb('emu','avd','name').splitlines()[0]=='TrajectoryReplay_API37_20261010'
 case=a.case_root.resolve();scene_path=case/'scenes/home_repair/scenario.json';scenario=load_scenario_v2(scene_path)
 data=json.loads(a.viewer_data.read_text());lane=data['lanes']['native'];raw=json.loads(scene_path.read_text())
 frozen=case/'frozen/runtime/dsh-osnative';runtime=out/'executor-source';shutil.copytree(frozen,runtime/'dsh-osnative');(runtime/'node_modules').symlink_to(ROOT/'runtime/node_modules',target_is_directory=True);(runtime/'dsh-osnative/node_modules').symlink_to(ROOT/'runtime/dsh-osnative/node_modules',target_is_directory=True)
 save('source-hashes.json',{str(f.relative_to(frozen)):hashlib.sha256(f.read_bytes()).hexdigest() for f in frozen.rglob('*') if f.is_file()})
 shutil.copyfile(case/'scenes/home_repair/runs/_notification_triage/decisions.jsonl',out/'saved-triage.jsonl')
 journal={'protocol':'showcase.action-replay.v1','scene':'home_repair','lane':'native','model_calls':0,'scoring':False,'source_report_sha256':lane['report_sha256'],
  'scenario_sha256':lane['scenario_sha256'],'apk_sha256':hashlib.sha256((ROOT/'apps/smarthome/app/build/outputs/apk/debug/app-debug.apk').read_bytes()).hexdigest(),
  'scope':'Continuous recorded native action execution through frozen production tools; user answers replayed; no observer navigation.',
  'initial_foreground':'Android launcher','frames':[],'actions':[],'complete':False}
 child=None;channel=None
 with BenchmarkDeviceLease.acquire(serial=SERIAL,run_id=out.name,runner='continuous-action-replay'):
  try:
   admission=inspect_benchmark_installation(serial=SERIAL);save('admission.json',admission);assert admission['verified']
   save('agent-enabled-for-replay.json',{'result':adb('shell','pm','enable','org.osnative.agent')})
   subprocess.run([sys.executable,str(ROOT/'scripts/provision_agent_permissions.py'),'--serial',SERIAL,'--output',str(out/'permissions.json')],check=True,stdout=subprocess.DEVNULL)
   child=subprocess.Popen(['node',str(ROOT/'runtime/scripts/showcase-action-executor.mjs'),str(out),str(runtime/'dsh-osnative')],stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=open(out/'executor.stderr','w'),text=True,bufsize=1)
   responses=queue.Queue()
   def reader():
    for line in child.stdout:
     if line.startswith('REPLAY '):responses.put(json.loads(line[7:]))
     else:
      with open(out/'executor.log','a') as f:f.write(line)
   threading.Thread(target=reader,daemon=True).start()
   assert responses.get(timeout=30)['ready']
   def rpc(payload,answer=None):
    child.stdin.write(json.dumps(payload,ensure_ascii=False)+'\n');child.stdin.flush();deadline=time.monotonic()+100;answered=False
    while time.monotonic()<deadline:
     try:
      result=responses.get(timeout=.3)
      if 'error' in result:raise RuntimeError(result['error'])
      return result
     except queue.Empty:
      if child.poll() is not None:raise RuntimeError('Executor exited; inspect stderr')
      if answer and not answered:
       pending=channel.pending()
       if pending:
        expected={q['id'] for q in payload['arguments']['questions']}
        assert {q.question_id for q in pending.questions}==expected
        decision=UserActionDecision('information',tuple(UserQuestionAnswer(x['id'],tuple(x.get('selected',[])),x.get('custom','')) for x in answer['answers']))
        receipt=channel.reply(pending,decision);save('answer-'+payload['call_id']+'.json',receipt);answered=True
    raise TimeoutError('Tool response timed out')
   adb('reverse','tcp:38437','tcp:38437')
   pairing=json.loads((out/'pairing.json').read_text())
   result=_adb_content_call('adb',SERIAL,'org.osnative.agent.research.provider','benchmark_pair',{'endpoint_b64':base64.b64encode(b'127.0.0.1:38437').decode(),'code':pairing['code']},timeout_seconds=45)
   assert result.get('ok'), 'Pairing failed'
   deadline=time.monotonic()+30
   while True:
    status=rpc({'op':'status'})
    if status['connected'] and status['catalog']['ready']:break
    assert time.monotonic()<deadline,'Capability catalog not ready';time.sleep(.3)
   save('executor-admission.json',status)
   if a.cleanup_only:
    result=rpc({'op':'control','operation':'disable'});save('disabled.json',result);assert result['ok'];return
   assert rpc({'op':'control','operation':'clear'})['ok']
   world=CalibrationLiveTransport(case_id='home_repair',session_id='osa_showcase_replay_20261010',serial=SERIAL)
   world.reset(raw['initial_scene']);save('initialization.json',world.receipts)
   check=inspect_benchmark_installation(serial=SERIAL);save('postreset-admission.json',check);assert check['verified']
   # One declared initial screen. Only recorded actions can navigate after this boundary.
   adb('shell','input','keyevent','KEYCODE_HOME')
   assert rpc({'op':'control','operation':'enable'})['ok']
   channel=AndroidTrustedActionChannel(SERIAL,lease_ms=120000);channel.attach()
   mapping={};oldnodes={};livenodes={};started=time.monotonic()
   def remap(value):
    if isinstance(value,str):return mapping.get(value,value)
    if isinstance(value,list):return [remap(v) for v in value]
    if isinstance(value,dict):return {k:remap(v) for k,v in value.items()}
    return value
   def parse(value):
    try:return json.loads(value)
    except ValueError:return None
   for node in scenario.timeline:
    world.advance_user_time(node.at_ms)
    if hasattr(node,'injections'):world.inject(node.injections,at_ms=node.at_ms)
    save('world-receipts.json',world.receipts)
    for step in [s for s in lane['steps'] if s['stage']==node.node_id]:
     number=step['index'];channel.renew()
     if step.get('details',{}).get('query_id'):
      body=step['details'];assert rpc({'op':'query','body':{k:body[k] for k in ('query_id','session_id','text')}})['accepted']
     if step.get('time') and step['clock']=='device':world.advance_user_time(int(datetime.datetime.fromisoformat(step['time'].replace('Z','+00:00')).timestamp()*1000))
     for action in step.get('actions',[]):
      original=parse(next(r['text'] for r in step['results'] if r['call_id']==action['call_id']))
      args=remap(action['arguments'])
      if 'node_handle' in action['arguments']:
       old=oldnodes[action['arguments']['node_handle']]
       candidates=[n for n in livenodes.values() if n.get('resource_id') and n.get('resource_id')==old.get('resource_id')]
       if len(candidates)!=1:candidates=[n for n in candidates if n.get('text')==old.get('text') and n.get('role')==old.get('role')]
       assert len(candidates)==1,('Unresolved GUI reference',number,old)
       args['node_handle']=candidates[0]['node_handle']
      payload={'name':action['name'],'arguments':args,'call_id':action['call_id'],'session':step['session']}
      response=rpc(payload,original if action['name']=='ask_user_question' else None);actual=response['value']
      journal['actions'].append({'step_index':number,'source':action,'executed_arguments':args,'result':actual})
      save('replay.json',journal)
      if isinstance(original,dict) and 'status' in original:
       assert actual.get('status')==original['status'],('Result status diverged',number,actual)
      if action['name']=='os_task_create':mapping[original['data']['task_id']]=actual['data']['task_id']
      if action['name']=='os_monitor_register':mapping[original['data']['monitor_id']]=actual['data']['monitor_id']
      if isinstance(original,dict) and isinstance(original.get('data'),dict):
       for n in original['data'].get('nodes',[]):oldnodes[n['node_handle']]=n
      if isinstance(actual,dict) and isinstance(actual.get('data'),dict) and 'nodes' in actual['data']:
       livenodes={n['node_handle']:n for n in actual['data']['nodes']}
     time.sleep(.35)
     image=adb('exec-out','screencap','-p',binary=True);assert image.startswith(b'\x89PNG\r\n\x1a\n')
     filename=f'step-{number:03}.png';(out/filename).write_bytes(image)
     journal['frames'].append({'step_index':number,'image':filename,'sha256':hashlib.sha256(image).hexdigest(),'source':step['source'],
      'state':{},'resource_version':None,'captured_at':datetime.datetime.now(datetime.timezone.utc).isoformat()})
     save('replay.json',journal);save('reference-map.json',mapping);print(number,step['title'],flush=True)
   save('final-state.json',world.readback());postcheck=inspect_benchmark_installation(serial=SERIAL);save('postcheck.json',postcheck);assert postcheck['verified']
   assert len(journal['frames'])==len(lane['steps']);journal['complete']=True;journal['elapsed_seconds']=time.monotonic()-started;save('replay.json',journal)
  except BaseException as exc:
   save('failure.json',{'error':str(exc),'completed_steps':len(journal['frames']),'model_calls':0});raise
  finally:
   if channel:
    try:channel.detach()
    except Exception:pass
   if child and child.poll() is None:
    try:save('disabled-on-exit.json',rpc({'op':'control','operation':'disable'}))
    except Exception as exc:save('disable-failure.json',{'error':str(exc)})
    child.terminate();child.wait(timeout=15)
   try:adb('reverse','--remove','tcp:38437')
   except Exception:pass
if __name__=='__main__':main()
