#!/usr/bin/env python3
"""Run preserved APKs on one disposable emulator. Usage: python3 -I tools/pdf-stage-device.py emulator-5580 APK_DIR NEW_REPORT_DIR [--class FQCN]."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import statistics
import subprocess
import sys
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('serial')
parser.add_argument('apks', type=Path, help='app-debug.apk and {app,engine,storage}-debug-androidTest.apk')
parser.add_argument('report', type=Path, help='New directory for complete raw logs and JSON summary')
parser.add_argument('--class', dest='test_class', help='Run only the named app instrumentation class or method')
args = parser.parse_args()
if not re.fullmatch(r'emulator-[0-9]+', args.serial):
    parser.error('An explicit emulator serial is required')
sdk = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT') or Path.home()/'Library/Android/sdk')
adb = [str(sdk/'platform-tools/adb'), '-s', args.serial]


def command(*argv, timeout=30):
    return subprocess.run(adb + list(map(str, argv)), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          check=True, timeout=timeout, text=True).stdout.strip()


api = command('shell', 'getprop', 'ro.build.version.sdk')
if api not in {'26', '36'} or command('shell', 'getprop', 'ro.kernel.qemu') != '1':
    parser.error('An API 26/36 test emulator is required')
if command('shell', 'getprop', 'sys.boot_completed') != '1':
    parser.error('Emulator has not finished booting')
modules = ['app'] if args.test_class else ['app', 'engine', 'storage']
apks = [args.apks/'app-debug.apk'] + [args.apks/f'{m}-debug-androidTest.apk' for m in modules]
if not all(p.is_file() for p in apks):
    parser.error('APK directory does not contain all required files')
args.report.mkdir(parents=True, exist_ok=False)
summary = {'serial': args.serial, 'api': int(api), 'fingerprint': command('shell', 'getprop', 'ro.build.fingerprint'),
           'sha256': {}, 'shelf_process_cold_total_ms': [], 'suites': {}}
for apk in apks:
    summary['sha256'][apk.name] = hashlib.sha256(apk.read_bytes()).hexdigest()
    out = command('install', '-r', '-t', apk, timeout=180)
    if 'Success' not in out:
        sys.exit(out)

main = 'cn.yuegou.app/.MainActivity'
command('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
command('shell', 'wm', 'dismiss-keyguard')
for i in range(3):
    start = command('shell', 'am', 'start', '-S', '-W', '-a', 'android.intent.action.MAIN', '-n', main)
    (args.report/f'shelf-start-{i+1}.txt').write_text(start+'\n')
    found = re.search(r'^TotalTime:\s*(\d+)', start, re.MULTILINE)
    if found and 'Status: ok' in start:
        summary['shelf_process_cold_total_ms'].append(int(found[1]))
if len(summary['shelf_process_cold_total_ms']) == 3:
    summary['shelf_process_cold_median_ms'] = statistics.median(summary['shelf_process_cold_total_ms'])
summary['time_note'] = 'am start -S -W TotalTime to launch activity, not PDF first pixel or interaction readiness'
ok = True
for module in modules:
    selector = (['-e', 'class', args.test_class] if args.test_class else
                ['-e', 'notClass', 'cn.yuegou.app.StageRegistrationUi,cn.yuegou.app.StageUpgradeUi,cn.yuegou.app.StageReimportUi'] if module == 'app' else [])
    started = time.monotonic()
    try:
        result = command('shell', 'am', 'instrument', '-w', *selector,
                         f'cn.yuegou.{module}.test/androidx.test.runner.AndroidJUnitRunner', timeout=1200)
    except subprocess.CalledProcessError as err:
        result = (err.stdout or '')+f'\nadb exit {err.returncode}'
    except subprocess.TimeoutExpired as err:
        partial = err.stdout or b''
        result = (partial.decode(errors='replace') if isinstance(partial, bytes) else partial)+'\nTIMEOUT'
    (args.report/f'{module}-tests.txt').write_text(result+'\n')
    match = re.search(r'^OK \((\d+) tests?\)\s*$', result, re.MULTILINE)
    summary['suites'][module] = {'elapsed_s': round(time.monotonic()-started, 3),
                                 'passed_tests': int(match[1]) if match else None}
    ok = ok and bool(match) and int(match[1]) > 0
    (args.report/'summary.json').write_text(json.dumps(summary, indent=2)+'\n')
print(json.dumps(summary, indent=2))
sys.exit(0 if ok else 1)
