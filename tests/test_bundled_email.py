"""Public Email packaging and the executable installation entry points."""
from contextlib import nullcontext
import hashlib
import json
import os
from pathlib import Path
import subprocess
from zipfile import ZipFile

import pytest

import osnative_apps as phone
import start_osnative
from experiment_config import load_experiment
from osnativeworld.android_app_registry import AndroidAppRegistry
from osnativeworld.benchmark.device_lease import BenchmarkDeviceLease

ROOT = Path(__file__).resolve().parents[1]


def fixture_root(tmp_path):
    catalog = Path('src/osnativeworld/benchmark/catalog/mobile_world_catalog.json')
    (tmp_path/catalog).parent.mkdir(parents=True)
    (tmp_path/catalog).write_bytes((ROOT/catalog).read_bytes())
    (tmp_path/'apks').mkdir()
    apk = tmp_path/'apks/email.apk'
    apk.write_text('com.dynamicworld.email')
    row = {'id':'email','display_name':'Email','package':'com.dynamicworld.email',
           'apk':'apks/email.apk','sha256':hashlib.sha256(apk.read_bytes()).hexdigest()}
    write_manifest(tmp_path,[row])
    return row


def write_manifest(root, apps):
    (root/'apks/additional-apps.json').write_text(json.dumps({
        'protocol':'osnative.bundled_apps.v1','apps':apps}))


def test_email_is_selectable_without_changing_frozen_profile():
    catalog = json.loads((ROOT/phone.CATALOG.relative_to(ROOT)).read_text())
    profile=catalog['profiles']['osnative-18']
    ids=profile['first_party']+profile['external']+profile['system']
    assert len(ids)==18 and 'email' not in ids
    registry=AndroidAppRegistry.from_catalog()
    resolved=registry.resolve(app_id='email')
    assert resolved.ok
    assert registry.packages_for(resolved.identity)==('com.dynamicworld.email',)
    assert resolved.identity.public_execution
    assert registry.known_identity_for_package('com.dynamicworld.email')==resolved.identity


@pytest.mark.parametrize('change', ['path','id','package','digest','duplicate_id','duplicate_package','reserved_id','reserved_package'])
def test_invalid_additional_app_is_rejected_before_copy(tmp_path,monkeypatch,change):
    row=fixture_root(tmp_path)
    monkeypatch.setattr(phone,'apk_identity',lambda p:Path(p).read_text())
    rows=[row]
    if change=='path':row['apk']='../outside.apk'
    elif change=='id':row['id']='../email'
    elif change=='package':row['package']='com.dynamicworld.email; echo bad'
    elif change=='digest':row['sha256']='0'*64
    elif change=='duplicate_id':rows.append(dict(row,package='com.dynamicworld.other'))
    elif change=='duplicate_package':rows.append(dict(row,id='other',apk='apks/other.apk'))
    elif change=='reserved_id':row.update(id='calendar',apk='apks/calendar.apk')
    elif change=='reserved_package':row['package']='org.osnative.agent'
    write_manifest(tmp_path,rows)
    with pytest.raises(ValueError):phone.prepare_bundled_apps(tmp_path)
    assert not (tmp_path/'apps').exists()


def test_additional_app_staging_checks_package_and_hash_offline(tmp_path,monkeypatch):
    row=fixture_root(tmp_path)
    monkeypatch.setattr(phone,'apk_identity',lambda p:Path(p).read_text())
    assert phone.prepare_bundled_apps(tmp_path)==1
    staged=tmp_path/'apps/email/app/build/outputs/apk/debug/app-debug.apk'
    assert hashlib.sha256(staged.read_bytes()).hexdigest()==row['sha256']
    assert json.loads(staged.with_name('output-metadata.json').read_text())['applicationId']==row['package']
    monkeypatch.setattr(phone,'apk_identity',lambda p:'com.dynamicworld.other')
    with pytest.raises(ValueError,match='different Android package'):
        phone.prepare_bundled_apps(tmp_path)


def test_default_start_installs_bundled_apps_on_selected_phone(tmp_path,monkeypatch):
    calls=[]
    monkeypatch.setattr(start_osnative,'ROOT',tmp_path)
    monkeypatch.setattr(start_osnative,'require_runtime_target',lambda *a:None)
    monkeypatch.setattr(start_osnative,'prepare_ondevice_runtime',lambda *a:['--clear-request-gate'])
    monkeypatch.setattr(start_osnative.BenchmarkDeviceLease,'acquire',lambda **kw:nullcontext())
    monkeypatch.setattr(start_osnative,'prepare_phone',lambda:None)
    monkeypatch.setattr(start_osnative,'inspect_available_phone',lambda **kw:{'verified':False})
    monkeypatch.setattr(start_osnative,'inspect_benchmark_installation',lambda **kw:{'verified':True})
    def run(args,**kw):
        assert kw['env']['OSA_DEPLOY_LEASE_HELD']=='emulator-5680'
        calls.append(args)
    monkeypatch.setattr(start_osnative.subprocess,'run',run)
    start_osnative.start(config=load_experiment(serial='emulator-5680'),headless=True)
    installs=[c for c in calls if 'scripts/install_apks.sh' in c]
    assert [c[c.index('--profile')+1] for c in installs]==['osnative-18','agent-base','bundled-apps']
    assert all(c[c.index('--serial')+1]=='emulator-5680' and '--no-build' in c for c in installs)


def fake_adb(tmp_path):
    bin_dir=tmp_path/'bin';bin_dir.mkdir()
    executable=bin_dir/'adb'
    executable.write_text('''#!/usr/bin/python3
import json,os,sys
from pathlib import Path
args=sys.argv[1:]
with Path(os.environ['FAKE_ADB_LOG']).open('a') as out:out.write(json.dumps(args)+'\\n')
if args[:2]!=['-s','emulator-5682']:sys.exit(91)
c=args[2:]
if c==['get-state']:print('device')
elif c==['shell','getprop','ro.build.version.sdk']:print('37')
elif c==['shell','getprop','ro.kernel.qemu']:print('1')
elif c[:3]==['install','-r','-t']:print('Success')
elif c==['shell','dumpsys','package','com.dynamicworld.email']:print('android.permission.POST_NOTIFICATIONS: granted='+('false' if os.environ.get('FAKE_DENY_PERMISSION') else 'true'))
elif c[:3]==['shell','pm','grant']:pass
elif c[:4]==['shell','cmd','package','resolve-activity']:print('com.dynamicworld.email/.MainActivity')
elif c==['shell','pm','path','com.dynamicworld.email']:print('package:/data/app/email/base.apk')
elif c==['shell','sha256sum','/data/app/email/base.apk']:print(os.environ['FAKE_APK_SHA']+'  /data/app/email/base.apk')
elif c==['exec-out','su','0','sha256sum','/data/app/email/base.apk']:print(os.environ['FAKE_APK_SHA']+'  /data/app/email/base.apk')
elif c==['shell','input','keyevent','KEYCODE_HOME']:pass
else:print('UNEXPECTED: '+repr(c),file=sys.stderr);sys.exit(92)
''')
    executable.chmod(0o755)
    log=tmp_path/'adb.jsonl'
    env={**os.environ,'PATH':str(bin_dir)+os.pathsep+os.environ['PATH'],
         'FAKE_ADB_LOG':str(log),'FAKE_APK_SHA':phone.bundled_apps()[0]['sha256']}
    env.pop('OSA_DEPLOY_LEASE_HELD',None)
    return env,log


def test_install_script_installs_only_email_and_reads_hash_without_reset(tmp_path):
    env,log=fake_adb(tmp_path)
    result=subprocess.run(['bash',str(ROOT/'scripts/install_apks.sh'),'--serial','emulator-5682',
                           '--profile','bundled-apps','--no-build'],env=env,text=True,capture_output=True,timeout=30)
    assert result.returncode==0,result.stdout+result.stderr
    calls=[json.loads(line) for line in log.read_text().splitlines()]
    installs=[c for c in calls if c[2:5]==['install','-r','-t']]
    assert len(installs)==1
    assert installs[0][-1].endswith('/apps/email/app/build/outputs/apk/debug/app-debug.apk')
    assert any(c[2:4]==['shell','sha256sum'] for c in calls)
    assert not any('uninstall' in c or 'clear' in c or 'broadcast' in c for c in calls)


def test_occupied_device_blocks_before_any_adb_call(tmp_path):
    env,log=fake_adb(tmp_path)
    with BenchmarkDeviceLease.acquire(serial='emulator-5682',run_id='test-user-viewer',runner='test'):
        result=subprocess.run(['bash',str(ROOT/'scripts/install_apks.sh'),'--serial','emulator-5682',
                               '--profile','bundled-apps','--no-build'],env=env,text=True,capture_output=True,timeout=15)
    assert result.returncode!=0 and 'benchmark_device_already_in_use' in result.stderr
    assert not log.exists()


@pytest.mark.parametrize('denied',[False,True])
def test_single_app_command_grants_and_verifies_notifications(tmp_path,denied):
    env,log=fake_adb(tmp_path)
    if denied:env['FAKE_DENY_PERMISSION']='1'
    result=subprocess.run([str(ROOT/'.venv/bin/python'),str(ROOT/'scripts/osnative_apps.py'),
                           'install','email','--serial','emulator-5682'],env=env,text=True,capture_output=True,timeout=30)
    if denied:
        assert result.returncode!=0 and 'Notification permission readback failed' in result.stderr
    else:
        assert result.returncode==0,result.stdout+result.stderr
        assert '"verified": true' in result.stdout
        assert 'bundled_publication' in result.stdout
    calls=[json.loads(line) for line in log.read_text().splitlines()]
    assert any(c[2:5]==['shell','pm','grant'] for c in calls)
    assert len([c for c in calls if c[2:5]==['install','-r','-t']])==1


def test_additional_install_refuses_implicit_world_reset(tmp_path):
    env,log=fake_adb(tmp_path)
    result=subprocess.run(['bash',str(ROOT/'scripts/install_apks.sh'),'--serial','emulator-5682',
                           '--profile','bundled-apps','--reset'],env=env,text=True,capture_output=True,timeout=15)
    assert result.returncode!=0 and 'do not apply to bundled-apps' in result.stderr
    assert not log.exists()


def test_publish_app_has_no_development_documents():
    assert not (ROOT/'apps/email/docs').exists()
    assert not (ROOT/'apps/email/releases').exists()
    assert not list((ROOT/'apps/email').rglob('*.md'))
    contract=json.loads((ROOT/'apps/email/contracts/email-function-contract.json').read_text())
    assert 'sourcesManifest' not in contract


def test_apk_skill_and_app_contract_ship_the_same_functions():
    canonical=json.loads((ROOT/'apps/email/contracts/email-function-contract.json').read_text())
    expected={f['name'] for f in canonical['functions']}
    skill=json.loads((ROOT/'runtime/dsh-osnative/skills/email/tool-contract.json').read_text())
    assert {t['function_id'] for t in skill['tools']}==expected and len(expected)==12
    assert all(t['package']=='com.dynamicworld.email' for t in skill['tools'])
    packaged = phone._workspace_apk(ROOT, 'email')
    if not packaged.exists():
        packaged = ROOT/'apks/email.apk'
    if not packaged.exists():
        # Source distributions validate the packaged assets before any build.
        assets = ROOT/'apps/email/app/src/main/assets'
        service=json.loads((assets/'email_function_contract.json').read_text())
        assert {f['name'] for f in service['functions']}==expected
        return
    with ZipFile(packaged) as apk:
        service=json.loads(apk.read('assets/email_function_contract.json'))
        assert {f['name'] for f in service['functions']}==expected
        assert apk.read('assets/email_app_functions.xml')==(ROOT/'apps/email/app/src/main/assets/email_app_functions.xml').read_bytes()


def test_published_skill_verifier_needs_no_development_documents():
    result=subprocess.run(['node',str(ROOT/'runtime/scripts/verify-skills.mjs')],
                           text=True,capture_output=True,timeout=30)
    assert result.returncode==0,result.stdout+result.stderr
    assert 'email' in result.stdout
