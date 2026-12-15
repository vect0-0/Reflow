#!/usr/bin/env python3
"""v2.1 shelf, accessibility and motion evidence on a named disposable emulator."""
import argparse
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('serial', help='An isolated emulator-NNNN')
p.add_argument('phase', choices=['matrix','inspect','tap','capture','motion','accessibility'])
p.add_argument('value', nargs='?')
p.add_argument('--out', type=Path, required=True)
a = p.parse_args()
if not re.fullmatch(r'emulator-[0-9]+', a.serial): p.error('Requires a test emulator')
out = a.out
out.mkdir(exist_ok=True, parents=True)
adb = [str(Path(os.environ.get('ANDROID_HOME') or Path.home()/'Library/Android/sdk')/'platform-tools/adb'), '-s', a.serial]
pkg = 'cn.yuegou.app'
name = a.value

def run(*args, data=None):
    return subprocess.run(adb + list(args), input=data, capture_output=True, check=True, timeout=120).stdout

def shell(*args):
    return run('shell', shlex.join(args)).decode().strip()

def save(name,obj):
    (out/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2))

def launch():
    shell('input','keyevent','KEYCODE_WAKEUP'); shell('wm','dismiss-keyguard')
    shell('am','start','-W','-n',pkg+'/.MainActivity')

def tree():
    shell('uiautomator','dump','/data/local/tmp/appearance-v21.xml')
    return ET.fromstring(run('exec-out','cat','/data/local/tmp/appearance-v21.xml'))

def labels(t):
    return [(n.get('text') or n.get('content-desc'),n.get('bounds')) for n in t.iter('node') if n.get('text') or n.get('content-desc')]

def tap(label, partial=False):
    for _ in range(3):
        items=labels(tree())
        for text,bounds in items:
            if (label in text if partial else label==text):
                x,y,r,b=map(int,re.findall(r'\d+',bounds));shell('input','tap',str((x+r)//2),str((y+b)//2));time.sleep(.4);return
    raise RuntimeError((label,items))

def capture(stem):
    t=tree(); (out/(stem+'.xml')).write_bytes(ET.tostring(t,encoding='utf-8'))
    if stem.startswith('landscape-'):
        (out/(stem+'.png')).write_bytes(run('exec-out','screencap','-p'))
        return
    import tempfile
    with tempfile.TemporaryDirectory(dir=out) as folder:
        run('emu','screenrecord','screenshot',str(Path(folder).resolve()))
        next(Path(folder).glob('*.png')).replace(out/(stem+'.png'))
    print(stem,flush=True)

def matrix():
    shell('am', 'force-stop', pkg)
    launch()
    for code, title in [('pine', '松间'), ('stars', '星台'), ('city', '晴窗')]:
        tap('装扮文库')
        tap(title)
        capture(code + '-preview')
        tap('取消试用')
        capture(code + '-cancelled')

def accessibility():
    keys=['font_scale','accelerometer_rotation','user_rotation']
    before={k:shell('settings','get','system',k) for k in keys}
    def change(k,v): shell('settings','put','system',k,v)
    try:
        for stem,font,rotation in [('landscape','1.0','1'),('large-text','2.0','0')]:
            change('accelerometer_rotation','0');change('user_rotation',rotation);change('font_scale',font)
            shell('am','force-stop',pkg);launch();capture(stem+'-shelf')
            if name:
                tap(name, True)
                capture(stem+'-reader')
    finally:
        for k in reversed(keys):
            if before[k]=='null':shell('settings','delete','system',k)
            else:change(k,before[k])
        save('device-settings.json',{'before':before,'restored':{k:shell('settings','get','system',k) for k in keys}})

def motion():
    if not name: p.error('Specify the name of a synthetic PDF on the shelf')
    shell('am','force-stop',pkg); launch(); tap(name, True); capture('motion-fit')
    film=out/'zoom-pan-fling.webm'
    run('emu','screenrecord','start','--size','540x1200','--fps','24',str(film.resolve()))
    try:
        events=[]
        def ev(t,c,v): events.append(f'{t}:{c}:{v}')
        def send():
            ev(0,0,0); result=run('emu','event','send',*events); assert b'OK' in result,result; events.clear();time.sleep(.04)
        for i in range(15):
            for slot in (0,1):
                ev(3,47,slot)
                if i==0: ev(3,57,500+slot);ev(3,58,75);ev(3,48,8)
                ev(3,53,round((540+(2*slot-1)*(200+i*10))*32767/1080));ev(3,54,round(820*32767/2400))
            send()
        for slot in (0,1): ev(3,47,slot);ev(3,57,-1)
        send();capture('motion-zoom')
        shell('input','swipe','700','1000','565','1000','560');capture('motion-pan');
        for y1,y2 in [('1800','400'),('400','1800'),('1800','400')]:shell('input','swipe','550',y1,'550',y2,'95');time.sleep(.4)
        capture('motion-fling')
    finally: run('emu','screenrecord','stop')

if shell('getprop','ro.kernel.qemu')!='1' or shell('getprop','ro.build.version.sdk') not in {'26','36'}:
    p.error('Requires an API 26 or 36 emulator')
if a.phase=='matrix': matrix()
elif a.phase=='motion': motion()
elif a.phase=='accessibility': accessibility()
elif a.phase=='inspect': print(labels(tree()))
elif a.phase=='tap': tap(a.value,True)
elif a.phase=='capture':capture(a.value)
