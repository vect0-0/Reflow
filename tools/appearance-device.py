#!/usr/bin/env python3
"""Appearance acceptance on the dedicated API 36 emulator. Run seed with the old installed APK, then upgrade APK, then matrix. Output is under build/reports. Never clears app data."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import time
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('phase', choices=['seed','upgrade','matrix','inspect','tap','capture','motion','accessibility'])
p.add_argument('value', nargs='?')
p.add_argument('--out', type=Path, default=root/'build/reports/appearance-5560')
a = p.parse_args()
out = a.out
out.mkdir(exist_ok=True, parents=True)
adb = [str(Path(os.environ.get('ANDROID_HOME') or Path.home()/'Library/Android/sdk')/'platform-tools/adb'), '-s', 'emulator-5560']
pkg = 'cn.yuegou.app'
fixture = root/'tests/fixtures/pdf-stage/stage-registration.pdf'
book = hashlib.sha256(fixture.read_bytes()).hexdigest()
name = '报名登记表.pdf'

def run(*args, data=None):
    return subprocess.run(adb + list(args), input=data, capture_output=True, check=True, timeout=120).stdout

def shell(*args):
    return run('shell', shlex.join(args)).decode().strip()

def db(sql):
    return shell('run-as',pkg,'sqlite3','databases/library.db',sql)

def put(path,data):
    run('shell','-T',f'run-as {pkg} sh -c '+shlex.quote('cat > '+shlex.quote(path)),data=data)

def save(name,obj):
    (out/name).write_text(json.dumps(obj,ensure_ascii=False,indent=2))

def launch():
    shell('input','keyevent','KEYCODE_WAKEUP'); shell('wm','dismiss-keyguard')
    shell('am','start','-W','-n',pkg+'/.MainActivity')

def tree():
    shell('uiautomator','dump','/data/local/tmp/appearance-5560.xml')
    return ET.fromstring(run('exec-out','cat','/data/local/tmp/appearance-5560.xml'))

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

def snapshot():
    return dict(uid=shell('run-as',pkg,'id','-u'),books=db('select * from books order by id'),annotations=db('select *,hex(boxes) from annotations order by id'.replace('*,hex(boxes)','id,book_id,page,start,end,quote,hex(boxes),body,created,updated,color,kind,author,parent_id')),flags=db('select * from item_flags order by id'),bookmarks=db('select * from bookmarks order by book_id,page'),pdf=shell('run-as',pkg,'sha256sum','files/library/'+book+'.pdf').split()[0])

def seed():
    if (out/'before.json').exists(): raise RuntimeError('Baseline already recorded')
    shell('am','force-stop',pkg); put('files/library/'+book+'.pdf',fixture.read_bytes())
    rect=struct.pack('>ffff',.0833,.465,.355,.497).hex()
    db(f"BEGIN; INSERT INTO books(id,name,pages,opened,encrypted,opened_at) VALUES('{book}','{name}',2,1,0,{int(time.time()*1000)}); INSERT INTO item_flags VALUES('{book}',0,1); INSERT INTO bookmarks VALUES('{book}',1); INSERT INTO annotations(book_id,id,page,start,end,quote,boxes,body,created,updated,kind,author,parent_id) VALUES('{book}','appearance-root',1,0,9,'付款期限 30 天',X'{rect}','请核对付款期限。',1700000000000,1700000000000,'discussion','林舟',NULL),('{book}','appearance-reply',1,0,0,'',X'','已核对，按合同保留 30 天。',1700000060000,1700000060000,'reply','周宁','appearance-root'); COMMIT;")
    pref='shared_prefs/reader_ink.xml'; prefs=ET.fromstring(run('exec-out','run-as',pkg,'cat',pref)); elem=prefs.find("boolean[@name='warm']")
    if elem is None: elem=ET.SubElement(prefs,'boolean',name='warm')
    elem.set('value','true'); put(pref,ET.tostring(prefs,encoding='utf-8'));launch();capture('before-shelf');save('before.json',snapshot());(out/'legacy-warm.xml').write_bytes(run('exec-out','run-as',pkg,'cat',pref))

def upgrade():
    apk=Path(a.value);assert 'Success' in run('install','-r','-t',str(apk)).decode();launch();capture('after-shelf');state=snapshot();save('after.json',state);assert state==json.loads((out/'before.json').read_text());save('candidate.json',{'apk':str(apk),'sha256':hashlib.sha256(apk.read_bytes()).hexdigest()});tap('外观');capture('migrated-warm');t=tree();assert any(n.get('checked')=='true' and any(c.get('text')=='暖色护眼' for c in n.iter()) for n in t.iter('node'));tap('完成')

themes={'original':'原色','proof':'校样','quest':'河谷远征','pixel':'掌机存档'}

def matrix():
    for code,label in themes.items():
        if a.value and code!=a.value: continue
        shell('am','force-stop',pkg); launch(); tap('外观'); tap(label)
        panel=tree(); assert any(n.get('checked')=='true' and any(c.get('text')==label for c in n.iter()) for n in panel.iter('node'))
        if any(n.get('checked')=='true' and any(c.get('text')=='暖色护眼' for c in n.iter()) for n in panel.iter('node')): tap('暖色护眼')
        tap('完成');capture(code+'-shelf');tap('继续阅读 ›');capture(code+'-reader');tap('林舟的批注',True);capture(code+'-discussion');tap('关闭');tap('全部批注');capture(code+'-list')

def open_sample_thread():
    if any('林舟的批注' in text for text,_ in labels(tree())):tap('林舟的批注',True)
    else:tap('全部批注');tap('请核对付款期限。')

def accessibility():
    keys=['font_scale','accelerometer_rotation','user_rotation']
    before={k:shell('settings','get','system',k) for k in keys}
    def change(k,v): shell('settings','put','system',k,v)
    try:
        for stem,font,rotation in [('landscape','1.0','1'),('large-text','1.6','0')]:
            change('accelerometer_rotation','0');change('user_rotation',rotation);change('font_scale',font)
            shell('am','force-stop',pkg);launch();capture(stem+'-shelf');tap(name);capture(stem+'-reader');open_sample_thread();capture(stem+'-discussion');tap('写回复');capture(stem+'-compose')
    finally:
        for k in reversed(keys):
            if before[k]=='null':shell('settings','delete','system',k)
            else:change(k,before[k])
        save('device-settings.json',{'before':before,'restored':{k:shell('settings','get','system',k) for k in keys}})

def motion():
    shell('am','force-stop',pkg);launch();tap('外观');tap('原色');tap('完成');tap(name);capture('motion-fit')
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

assert shell('getprop','ro.kernel.qemu')=='1'
if a.phase=='seed': seed()
elif a.phase=='upgrade': upgrade()
elif a.phase=='matrix': matrix()
elif a.phase=='motion': motion()
elif a.phase=='accessibility': accessibility()
elif a.phase=='inspect': print(labels(tree()))
elif a.phase=='tap': tap(a.value,True)
elif a.phase=='capture':capture(a.value)
