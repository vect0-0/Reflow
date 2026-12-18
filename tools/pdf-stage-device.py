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

sys.path.insert(0, str(Path(__file__).resolve().parent))
from device_gate import SPECIAL, install, run

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('serial')
parser.add_argument('apks', type=Path, help='app-debug.apk and {app,engine,storage}-debug-androidTest.apk')
parser.add_argument('report', type=Path, help='New directory for complete raw logs and JSON summary')
selection = parser.add_mutually_exclusive_group()
selection.add_argument('--class', dest='test_class', help='Run only the named app instrumentation class or method')
selection.add_argument('--libraries', action='store_true', help='Run storage and engine only')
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
modules = ['storage', 'engine'] if args.libraries else ['app'] if args.test_class else ['app', 'engine', 'storage']
apks = [] if args.libraries else [args.apks/'app-debug.apk']
apks.extend(args.apks/f'{m}-debug-androidTest.apk' for m in modules)
if not all(p.is_file() for p in apks):
    parser.error('APK directory does not contain all required files')
args.report.mkdir(parents=True, exist_ok=False)
summary = {'serial': args.serial, 'api': int(api), 'fingerprint': command('shell', 'getprop', 'ro.build.fingerprint'),
           'abi': command('shell', 'getprop', 'ro.product.cpu.abi'), 'separate_suites': SPECIAL,
           'sha256': {}, 'shelf_process_cold_total_ms': [], 'suites': {}}
for apk in apks:
    summary['sha256'][apk.name] = hashlib.sha256(apk.read_bytes()).hexdigest()
    (args.report/'summary.json').write_text(json.dumps(summary, indent=2)+'\n')
    install(adb, apk, args.report)

main = 'cn.yuegou.app/.MainActivity'
command('shell', 'input', 'keyevent', 'KEYCODE_WAKEUP')
command('shell', 'wm', 'dismiss-keyguard')
for i in range(0 if args.libraries else 3):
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
    # HandsetUiCheck requires explicit opt-in, including when selected by class or method.
    extra = ("-e", "stageHandset", "ui") if module == "app" else ()
    result = run(adb, module, args.report/f'{module}-tests.txt', args.test_class, extra=extra)
    summary['suites'][module] = result
    ok = ok and result['ok']
    (args.report/'summary.json').write_text(json.dumps(summary, indent=2)+'\n')
print(args.report/'summary.json')
sys.exit(0 if ok else 1)
