#!/usr/bin/env python3
"""Usage: python3 -I tools/pdf-stage-upgrade.py emulator-N BASELINE.apk CANDIDATE_DIR QA-TEST.apk NEW_DIR
Use a disposable API 26 emulator with SQLite CLI. Refuses any populated book database.
Seeds only rows into the genuine baseline-created v6 schema and tests the actual same-signature upgrade.
"""
import argparse, hashlib, json, os, re, shlex, struct, subprocess, sys, time
from pathlib import Path
p=argparse.ArgumentParser(description=__doc__)
p.add_argument('serial'); p.add_argument('baseline',type=Path);p.add_argument('candidate',type=Path);p.add_argument('test',type=Path);p.add_argument('out',type=Path)
a=p.parse_args(); root=Path(__file__).resolve().parents[1]
if not re.fullmatch(r'emulator-[0-9]+',a.serial):p.error('test emulator required')
adb=[str(Path(os.environ.get('ANDROID_HOME') or Path.home()/'Library/Android/sdk')/'platform-tools/adb'),'-s',a.serial]; pkg='cn.yuegou.app'
def cmd(*args,stdin=None): return subprocess.run(adb+list(map(str,args)),input=stdin,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,check=True,timeout=180).stdout
def shell(*args): return cmd('shell',shlex.join(args)).decode().strip()
def db(sql):return shell('run-as',pkg,'sqlite3','databases/library.db',sql)
def put(path,data):cmd('shell','-T',f'run-as {pkg} sh -c "cat >{path}"',stdin=data)
def uid():return re.search(r'userId=(\d+)',shell('dumpsys','package',pkg))[1]
def digest(b):return hashlib.sha256(b).hexdigest()
if shell('getprop','ro.kernel.qemu')!='1' or shell('getprop','ro.build.version.sdk')!='26':p.error('API 26 emulator required')
if 'package:'+pkg in shell('pm','list','packages',pkg).splitlines():
    existing=db('pragma user_version;select count(*) from books;')
    if existing!='6\n0':p.error('Use an empty isolated emulator; v6 preinstalled with zero books is also allowed')
a.out.mkdir(parents=True,exist_ok=False)
def install(apk):assert 'Success' in cmd('install','-r','-t',apk).decode()
install(a.baseline); shell('am','start','-W','-n',pkg+'/.MainActivity'); shell('am','force-stop',pkg)
assert db('pragma user_version;select count(*) from books;')=='6\n0'
source=(root/'app/src/debug/assets/reflow-acceptance-15.pdf').read_bytes(); book=digest(source)
shell('run-as',pkg,'mkdir','-p','files/library','shared_prefs'); put('files/library/'+book+'.pdf',source)
rect=struct.pack('>ffff',.25,.45,.46,.49).hex()
db(f"BEGIN; INSERT INTO books(id,name,pages,opened,encrypted,opened_at) VALUES('{book}','stage-upgrade-15.pdf',15,1,0,1600000000); INSERT INTO item_flags VALUES('{book}',0,1); INSERT INTO bookmarks VALUES('{book}',12); INSERT INTO page_notes VALUES('{book}',12,'升级前的整页便签'); INSERT INTO annotations VALUES('{book}','stage-legacy-highlight',12,0,1,'验',X'{rect}',NULL,100,100,1155327); COMMIT;")
put('shared_prefs/library_positions.xml',f'<?xml version="1.0"?><map><int name="{book}" value="12"/></map>'.encode())
# Valid legacy-format .rfb archive of this original with a page 12 note and bookmark.
def i(n):return struct.pack('>i',n)
def text(s):b=s.encode();return i(len(b))+b
b=i(0x52464231)+i(1)+struct.pack('>H',64)+book.encode()+text('stage-upgrade-15.pdf')+i(15)+i(12)+bytes([0,1,0])+i(1)+i(12)+i(1)+i(12)+text('升级前的整页便签')+i(0)+struct.pack('>q',len(source))+source
backup=b+hashlib.sha256(b).digest();path='/sdcard/Download/stage-upgrade-'+str(time.time_ns())+'.rfb'; f=a.out/'legacy.rfb';f.write_bytes(backup);cmd('push',f,path)
queries={'version':'pragma user_version','book':'select id,name,pages,encrypted from books','flags':'select * from item_flags','bookmark':'select * from bookmarks','note':'select * from page_notes','highlight':'select id,page,quote,hex(boxes),color from annotations'}
def snapshot():return {k:db(v) for k,v in queries.items()} | {'uid':uid(),'source_sha':digest(cmd('exec-out','run-as',pkg,'cat','files/library/'+book+'.pdf')),'external_backup_sha':digest(cmd('exec-out','cat',path))}
before=snapshot(); before['old_pref']=shell('run-as',pkg,'cat','shared_prefs/library_positions.xml');(a.out/'before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2));assert before['source_sha']==book and before['external_backup_sha']==digest(backup)
install(a.candidate/'app-debug.apk');shell('am','start','-W','-n',pkg+'/.MainActivity');time.sleep(1);after=snapshot();after['position']=db('select position from books');(a.out/'after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2));assert after['position']=='12' and after['version']=='7';assert all(before[k]==after[k] for k in ['book','flags','bookmark','note','highlight','uid','source_sha','external_backup_sha'])
install(a.test);shell('input','keyevent','KEYCODE_WAKEUP');shell('wm','dismiss-keyguard');shell('svc','power','stayon','true')
result=shell('am','instrument','-w','-e','class','cn.yuegou.app.StageUpgradeUi#upgradeReopensEditDelete','-e','stageUpgrade','yes',pkg+'.test/androidx.test.runner.AndroidJUnitRunner');(a.out/'ui.txt').write_text(result);print(result);assert 'OK (1 test)' in result
last=snapshot();last['position']=db('select position from books');(a.out/'final.json').write_text(json.dumps(last,ensure_ascii=False,indent=2));assert all(before[k]==last[k] for k in ['book','flags','bookmark','highlight','uid','source_sha','external_backup_sha']);assert last['position']=='12'
(a.out/'sha.json').write_text(json.dumps({str(f):digest(f.read_bytes()) for f in [a.baseline,a.candidate/'app-debug.apk',a.test]},indent=2));print(a.out)
