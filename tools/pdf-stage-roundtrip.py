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
import time
import uuid
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from device_gate import install, run

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('serial'); p.add_argument('apks', type=Path); p.add_argument('report', type=Path)
p.add_argument('--defer-pdfkit', action='store_true', help='Verify the archived PDFs in a separate macOS job')
a = p.parse_args()
if not __debug__: p.error("Requires assertions (-O is not supported)")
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
    install(adb, apk, a.report)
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
result = run(adb, 'app', a.report/'ui.txt', 'cn.yuegou.app.StageRegistrationUi',
             ['-e','stageFixture',uid], timeout=420)
if not result['ok']:
    (a.report/'failed-view.png').write_bytes(call('exec-out','screencap','-p'))
    sys.exit(1)
for name in ['photo','order']:
    value=call('exec-out','run-as',app,'cat',f'cache/stage-{name}.png')
    if value.startswith(b'\x89PNG'): (a.report/f'{name}.png').write_bytes(value)
files=shell('ls',out).splitlines(); assert len(files)==1 and files[0].endswith('.pdf'),files
call('pull',out+'/'+files[0],a.report/'edited.pdf')
for attempt in range(40):
    shared = call('exec-out','run-as',app+'.test','cat','files/stage-received.pdf')
    if shared.startswith(b'%PDF-') and len(shared) >= source.stat().st_size: break
    time.sleep(.25)
(a.report/'shared-original.pdf').write_bytes(shared)
cmd=['swift',str(root/'tools/verify-pdf-stage.swift'),'candidate',str(source),str(a.report/'edited.pdf'),str(a.report/'shared-original.pdf'),'报名甲',str(a.report/'external-render')]
assert (a.report/'shared-original.pdf').read_bytes() == source.read_bytes()
if not a.defer_pdfkit:
    with (a.report/'pdfkit.txt').open('w') as f: subprocess.run(cmd,stdout=f,check=True)
print(a.report.resolve())
reimport_name=uid+'-export.pdf'
with (a.report/'edited.pdf').open('rb') as f:
    call('shell','-T',f'run-as {app} sh -c "cat >cache/finished-outputs/{reimport_name}"',stdin=f)
reopen = run(adb, 'app', a.report/'reimport.txt', 'cn.yuegou.app.StageReimportUi',
             ['-e','stageReimport',reimport_name], timeout=180)
sys.exit(0 if reopen['ok'] else 1)
