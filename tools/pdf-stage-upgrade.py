#!/usr/bin/env python3
"""Check a real v8 -> v10 upgrade on a fresh API 26/36 emulator. No uninstall or data reset."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import struct
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
from device_gate import ROOT, install, run

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("serial")
for arg in ("baseline", "candidate", "test", "out"):
    parser.add_argument(arg, type=Path)
a = parser.parse_args()
if not __debug__ or not re.fullmatch(r"emulator-\d+", a.serial):
    parser.error("Use a test emulator with assertions enabled")
sdk = Path(os.environ.get("ANDROID_HOME") or Path.home() / "Library/Android/sdk")
adb = [str(sdk / "platform-tools/adb"), "-s", a.serial]
pkg = "cn.yuegou.app"
candidate = a.candidate / "app-debug.apk"
signer = sorted((sdk / "build-tools").glob("*/apksigner"))[-1]


def cmd(*args, stdin=None):
    return subprocess.run(adb + list(args), input=stdin, stdout=subprocess.PIPE,
                          check=True, timeout=180).stdout


def shell(*args):
    return cmd("shell", shlex.join(args)).decode().strip()


def db(sql):
    return shell("run-as", pkg, "sqlite3", "databases/library.db", sql)


def launch():
    shell("am", "start", "-S", "-W", "-n", pkg + "/.MainActivity")
    time.sleep(2)
    shell("am", "force-stop", pkg)


def put(path, data):
    cmd("shell", "-T", f'run-as {pkg} sh -c "cat >{path}"', stdin=data)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def certificate(apk):
    output = subprocess.check_output([signer, "verify", "--print-certs", apk], text=True)
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", output, re.M)
    assert len(certs) == 1
    return certs[0]


if shell("getprop", "ro.kernel.qemu") != "1" or shell("getprop", "ro.build.version.sdk") not in {"26", "36"}:
    parser.error("API 26/36 emulator required")
if shell("pm", "list", "packages", pkg):
    parser.error("Requires a fresh, isolated emulator without Reflow installed")
if len({certificate(apk) for apk in [a.baseline, candidate, a.test]}) != 1:
    parser.error("Signing certificates do not match. Nothing was installed.")
a.out.mkdir(parents=True, exist_ok=False)
(a.out / "sha.json").write_text(json.dumps({f.name: digest(f.read_bytes())
    for f in (candidate, a.test)} | {"baseline": digest(a.baseline.read_bytes())}, indent=2))
install(adb, a.baseline, a.out, "baseline-")
launch()
assert db("pragma user_version; select count(*) from books;") == "8\n0"
source = (ROOT / "app/src/debug/assets/reflow-acceptance-15.pdf").read_bytes()
book = digest(source)
second = source + b"\n% separate fixture\n"
saved_id = digest(second)
asset = f"files/working/{saved_id}/saved-upgrade.pdf"
shell("run-as", pkg, "mkdir", "-p", "files/library", f"files/working/{saved_id}")
put(f"files/library/{book}.pdf", source)
put(f"files/library/{saved_id}.pdf", second)
put(asset, source)
rect = struct.pack(">ffff", .25, .45, .46, .49).hex()
db(f"""BEGIN;
INSERT INTO books(id,name,pages,opened,opened_at,position) VALUES('{book}','stage-upgrade-15.pdf',15,2,1600000000,12);
INSERT INTO books(id,name,pages,opened,opened_at,position,revision,working_asset)
VALUES('{saved_id}','saved.pdf',15,1,1500000000,5,1,'saved-upgrade.pdf');
INSERT INTO item_flags VALUES('{book}',0,1);
INSERT INTO bookmarks VALUES('{book}',12);
INSERT INTO page_notes VALUES('{book}',12,'升级前的整页便签');
INSERT INTO annotations(book_id,id,page,start,end,quote,boxes,body,created,updated,color)
VALUES('{book}','stage-legacy-highlight',12,0,1,'验',X'{rect}',NULL,100,100,1155327);
INSERT INTO book_sources VALUES('v8-source','{book}','alias.pdf',NULL,{len(source)});
COMMIT;""")

# External legacy-format archive must survive untouched.
def text(value):
    data = value.encode()
    return struct.pack(">i", len(data)) + data


archive = (struct.pack(">iiH", 0x52464231, 1, 64) + book.encode() + text("stage-upgrade-15.pdf")
           + struct.pack(">iiBBBiiii", 15, 12, 0, 1, 0, 1, 12, 1, 12) + text("升级前的整页便签")
           + struct.pack(">iq", 0, len(source)) + source)
backup = archive + hashlib.sha256(archive).digest()
path = f"/sdcard/Download/stage-upgrade-{time.time_ns()}.rfb"
cmd("shell", "-T", "cat >" + path, stdin=backup)


def snapshot(name):
    result = {
        "uid": re.search(r"(?:userId|appId)=(\d+)", shell("dumpsys", "package", pkg))[1],
        "books": db("SELECT id,name,pages,encrypted,position,revision,working_asset FROM books ORDER BY id"),
        "bookmark": db("SELECT * FROM bookmarks"), "note": db("SELECT * FROM page_notes"),
        "flags": db("SELECT * FROM item_flags"), "source": db("SELECT id,book_id,name FROM book_sources"),
        "highlight": db("SELECT id,page,quote,hex(boxes),color,kind FROM annotations"),
        "backup": digest(cmd("exec-out", "cat", path))
    }
    for relative, expected in [(asset, book), (f"files/library/{book}.pdf", book),
                               (f"files/library/{saved_id}.pdf", saved_id)]:
        result[relative] = digest(cmd("exec-out", "run-as", pkg, "cat", relative))
        assert result[relative] == expected
    assert result["backup"] == digest(backup)
    (a.out / f"{name}.json").write_text(json.dumps(result, ensure_ascii=False, indent=2))
    return result


before = snapshot("v8")
install(adb, candidate, a.out)
for iteration in range(2):
    launch()
    assert db("PRAGMA user_version; PRAGMA foreign_key_check;") == "10"
    assert db("SELECT count(*) FROM items WHERE book_id=item_id; SELECT count(*) FROM personal_notes;") == "2\n0"
    assert snapshot(f"upgraded-{iteration}") == before
install(adb, a.test, a.out)
shell("input", "keyevent", "KEYCODE_WAKEUP")
shell("wm", "dismiss-keyguard")
result = run(adb, "app", a.out / "ui.txt", "cn.yuegou.app.StageUpgradeUi",
             ["-e", "stageUpgrade", "yes"], timeout=420)
if not result["ok"]:
    sys.exit(1)
assert db(f"SELECT position FROM books WHERE id='{book}'") == "12"
assert db("PRAGMA foreign_key_check") == ""
assert digest(cmd("exec-out", "cat", path)) == digest(backup)
assert digest(cmd("exec-out", "run-as", pkg, "cat", f"files/library/{book}.pdf")) == book
