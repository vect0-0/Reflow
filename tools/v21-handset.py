"""Only the dedicated synthetic PDF probe on the explicitly authorized USB DVC-AN20."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import statistics

p = argparse.ArgumentParser(description=__doc__)
p.add_argument("digest")
p.add_argument("report", type=Path)
p.add_argument("--warm",action="store_true")
p.add_argument("--cold",action="store_true")
a = p.parse_args()
if not (a.warm or a.cold):
    p.error("select --warm and/or --cold")
adb = Path(os.environ.get("ANDROID_HOME", Path.home()/"Library/Android/sdk"))/"platform-tools/adb"


def shell(*args):
    return subprocess.check_output([adb,"-d","shell",*args],timeout=90,text=True).strip()


assert shell("getprop","ro.product.model").replace("_","-")=="DVC-AN20"
apk = shell("pm","path","cn.yuegou.app").split("package:")[1]
assert shell("sha256sum",apk).split()[0] == a.digest
a.report.mkdir(parents=True,exist_ok=False)
for mode in ["warm","cold"]:
    if not getattr(a,mode):
        continue
    times=[]
    for j in range(1 if mode=="warm" else 5):
        shell("input","keyevent","KEYCODE_WAKEUP")
        policy=shell("dumpsys","window","policy")
        if "showing=true" in policy and "secure=false" in policy:
            shell("wm","dismiss-keyguard")
        count=6 if mode=="warm" else 1
        reply=shell("am","instrument","-w","-e","count",str(count),"-e","stageHandset","paper",
                    "-e","class","cn.yuegou.app.StageRegistrationUi",
                    "cn.yuegou.app.test/androidx.test.runner.AndroidJUnitRunner")
        (a.report/f"{mode}-{j}.txt").write_text(reply)
        rows=[int(t) for t in re.findall(r"raster_ms=(\d+)",reply)]
        print(mode,j,rows,flush=True)
        if "OK (1 test)" not in reply or len(rows)!=count:
            raise SystemExit("Measurement failed; see raw log.")
        times.extend(rows[1:] if count==6 else rows)
    print(mode,"median ms",statistics.median(times),flush=True)
