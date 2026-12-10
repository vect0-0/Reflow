#!/usr/bin/env python3
"""Replay the Reader, Form, Organizer, SAF export and Sharesheet on one test emulator.
Usage: python3 -I tools/pdf-stage-roundtrip.py emulator-5580 APK_DIR NEW_EVIDENCE_DIR
Uses the installed synthetic share receiver from app-debug-androidTest.apk. Never targets hardware.
"""
import argparse
import hashlib
import os
import re
import subprocess
import sys
import uuid
from pathlib import Path

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('serial'); p.add_argument('apks', type=Path); p.add_argument('report', type=Path)
a = p.parse_args()
if not re.fullmatch(r'emulator-\d+', a.serial): p.error('Specify a test emulator serial')
root = Path(__file__).resolve().parents[1]
fx = root/'tests/fixtures/pdf-stage'
source = fx/'stage-registration.pdf'
sdk = Path(os.environ.get('ANDROID_HOME') or Path.home()/'Library/Android/sdk')
adb = [str(sdk/'platform-tools/adb'), '-s', a.serial]

def call(*cmd, **options):
    return subprocess.run(adb+list(map(str,cmd)),check=True,stdout=subprocess.PIPE,timeout=options.pop('timeout',90),**options).stdout

def shell(*args): return call('shell', *args).decode().strip()

if shell('getprop','ro.kernel.qemu') != '1' or shell('getprop','ro.build.version.sdk') not in {'26','36'}: p.error('Requires API 26/36 emulator')
a.report.mkdir(parents=True,exist_ok=False)
uid = 'stage-'+uuid.uuid4().hex[:8]
for name in ['app-debug.apk','app-debug-androidTest.apk']:
    apk = a.apks/name
    (a.report/(name+'.sha256')).write_text(hashlib.sha256(apk.read_bytes()).hexdigest()+'\n')
    assert b'Success' in call('install','-r','-t',apk)
shell('input','keyevent','KEYCODE_WAKEUP'); shell('wm','dismiss-keyguard'); shell('svc','power','stayon','true')
out = f'/sdcard/Download/{uid}'
shell('mkdir','-p',out)
call('push',str(fx),'/sdcard/Download/')
for image in ('stage-proof-portrait.jpg','stage-proof-landscape.png'):
    shell('am','broadcast','-a','android.intent.action.MEDIA_SCANNER_SCAN_FILE','-d','file:///sdcard/Download/pdf-stage/'+image)
app='cn.yuegou.app'
shell('run-as',app,'mkdir','-p','cache/finished-outputs')
with source.open('rb') as file:
    call('shell','-T',f'run-as {app} sh -c "cat >cache/finished-outputs/{uid}.pdf"',stdin=file)
assert source.read_bytes() == call('exec-out','run-as',app,'cat',f'cache/finished-outputs/{uid}.pdf')
shell('run-as',app+'.test','rm','-f','files/stage-received.pdf')
result = call('shell','am','instrument','-w','-e','class','cn.yuegou.app.StageRegistrationUi','-e','stageFixture',uid,
              app+'.test/androidx.test.runner.AndroidJUnitRunner',timeout=420).decode()
(a.report/'ui.txt').write_text(result)
for name in ['photo','order']:
    value=call('exec-out','run-as',app,'cat',f'cache/stage-{name}.png')
    if value.startswith(b'\x89PNG'): (a.report/f'{name}.png').write_bytes(value)
if 'OK (1 test)' not in result:
    (a.report/'failed-view.png').write_bytes(call('exec-out','screencap','-p'))
    print(result,file=sys.stderr); sys.exit(1)
files=shell('ls',out).splitlines(); assert len(files)==1 and files[0].endswith('.pdf'),files
call('pull',out+'/'+files[0],a.report/'edited.pdf')
(a.report/'shared-original.pdf').write_bytes(call('exec-out','run-as',app+'.test','cat','files/stage-received.pdf'))
cmd=['swift',str(root/'tools/verify-pdf-stage.swift'),'candidate',str(source),str(a.report/'edited.pdf'),str(a.report/'shared-original.pdf'),'报名甲',str(a.report/'external-render')]
with (a.report/'pdfkit.txt').open('w') as f: status=subprocess.run(cmd,stdout=f).returncode
print(a.report.resolve())
if status: sys.exit(status)
reimport_name=uid+'-export.pdf'
with (a.report/'edited.pdf').open('rb') as f:
    call('shell','-T',f'run-as {app} sh -c "cat >cache/finished-outputs/{reimport_name}"',stdin=f)
reopen = call('shell','am','instrument','-w','-e','class','cn.yuegou.app.StageReimportUi',
              '-e','stageReimport',reimport_name,app+'.test/androidx.test.runner.AndroidJUnitRunner',timeout=180).decode()
(a.report/'reimport.txt').write_text(reopen)
print(reopen); sys.exit(0 if 'OK (1 test)' in reopen else 1)
