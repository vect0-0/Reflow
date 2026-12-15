"""Measure A00 fixtures through the dedicated probe on one authorized USB DVC-AN20."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import statistics
import subprocess
import time


ROOT = Path(__file__).resolve().parents[1]
ADB = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "platform-tools/adb"
APP = "cn.yuegou.app"
CACHE = "cache/v21-measure"
SAMPLES = ("paper.pdf", "pages.pdf", "mixed.pdf", "large.pdf", "scan.pdf",
           "protected.pdf", "record.txt", "readme.md", "long.txt", "article.html")
COUNTS = {"warm": 6, "cold": 1, "miss": 5, "gesture": 1}


def shell(*args):
    return subprocess.check_output([ADB, "-d", "shell", shlex.join(args)],
                                   text=True, timeout=90).strip()


def app(*args):
    return shell("run-as", APP, *args)


def apk_sha(package):
    match = re.fullmatch(r"package:(/[^\n]+\.apk)", shell("pm", "path", package))
    if not match:
        raise RuntimeError("Expected one installed APK for " + package)
    digest = shell("sha256sum", match[1]).split()[0]
    if not re.fullmatch("[0-9a-f]{64}", digest):
        raise RuntimeError("No APK digest for " + package)
    return digest


def device(digest):
    model = shell("getprop", "ro.product.model").replace("_", "-")
    if model != "DVC-AN20" or apk_sha(APP) != digest:
        raise RuntimeError("USB handset model or candidate SHA-256 mismatch")
    return {"model": model, "api": shell("getprop", "ro.build.version.sdk"),
            "apk_sha256": digest, "test_apk_sha256": apk_sha(APP + ".test")}


def fixtures(samples):
    names = list(samples)
    if "article.html" in names:
        names.extend(f"{i}.png" for i in range(8))
    rows = json.loads((ROOT / "docs/v2/A00-v2.1.json").read_text())
    selected = {}
    for name in names:
        path = "build/a00/" + name
        row, = [r for r in rows if r["file"] == path]
        source = ROOT / path
        digest = hashlib.sha256()
        with source.open("rb") as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b""):
                digest.update(chunk)
        if digest.hexdigest() != row["sha256"] or source.stat().st_size != row["bytes"]:
            raise RuntimeError("Local fixture differs from A00: " + name)
        selected[name] = row
    return selected


def remote_matches(path, row):
    # A failed digest command, a symlink or a directory must never mean "absent".
    state = app("sh", "-c", 'if [ -L "$1" ]; then exit 1; '
                'elif [ ! -e "$1" ]; then echo absent; '
                'elif [ -f "$1" ]; then sha256sum "$1"; else exit 1; fi', "check", path)
    if state == "absent":
        return False
    if not state.startswith(row["sha256"] + " ") or int(app("stat", "-c", "%s", path)) != row["bytes"]:
        raise RuntimeError("Device file differs from A00; left untouched: " + path)
    return True


def transfer(path, row):
    # dd would truncate an existing path. Write inside a fresh private directory
    # and move without replacing an existing file only after verifying the bytes.
    folder = app("mktemp", "-d", CACHE + "/.a00-XXXXXXXX")
    if not re.fullmatch(CACHE + r"/\.a00-[a-zA-Z0-9]{8}", folder):
        raise RuntimeError("Unexpected staging directory")
    tmp = folder + "/fixture"
    try:
        with (ROOT / row["file"]).open("rb") as source:
            subprocess.run([ADB, "-d", "shell", "-T", "run-as", APP, "dd", "bs=65536", "of=" + tmp],
                           stdin=source, timeout=900, check=True)
        if not remote_matches(tmp, row):
            raise RuntimeError("Incomplete USB transfer for " + path)
        app("mv", "-n", tmp, path)
        if not remote_matches(path, row):
            raise RuntimeError("Missing published fixture: " + path)
    finally:
        app("rm", "-f", tmp)
        app("rmdir", folder)


def require_space(required):
    free = int(shell("df", "-k", "/data").splitlines()[-1].split()[-3]) * 1024
    if free < required + 1024**3:
        raise RuntimeError(f"Insufficient free space: {free} bytes, need {required} plus 1 GiB reserve")


def stage(files):
    app("sh", "-c", f"[ ! -L cache ] && [ ! -L {CACHE} ] && mkdir -p {CACHE}")
    missing = {}
    for name, row in files.items():
        path = CACHE + "/A00-" + name
        if not remote_matches(path, row):
            missing[path] = row
    # Include application-owned imports and room for a working copy of the largest input.
    require_space(sum(row["bytes"] for row in missing.values()) +
                  sum(row["bytes"] for row in files.values()) +
                  max(row["bytes"] for row in files.values()))
    for path, row in missing.items():
        print("Staging", path, row["bytes"], flush=True)
        transfer(path, row)


def measure(sample, row, mode, index, report):
    count = COUNTS[mode]
    log = report / f"{sample}-{mode}-{index}.txt"
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    policy = shell("dumpsys", "window", "policy")
    if "showing=true" in policy and "secure=false" in policy:
        shell("wm", "dismiss-keyguard")
    command = [ADB, "-d", "shell", "am", "instrument", "-w",
               "-e", "stageHandset", "paper", "-e", "sample", sample,
               "-e", "mode", mode, "-e", "count", str(count),
               "-e", "fixtureHash", row["sha256"], "-e", "fixtureBytes", str(row["bytes"]),
               "-e", "class", APP + ".StageRegistrationUi",
               APP + ".test/androidx.test.runner.AndroidJUnitRunner"]
    start = time.monotonic()
    with log.open("xb") as out:
        try:
            code = subprocess.run(command, timeout=900, stdout=out, stderr=subprocess.STDOUT).returncode
        except subprocess.TimeoutExpired:
            code = None
            out.write(b"\nHost timeout after 900s; remote status unknown.\n")
    text = log.read_text(errors="replace")
    values = [int(ms) for ms in re.findall(r"\braster_ms=(\d+)\b", text)]
    identity = f"verified_sample={sample} fixture_sha256={row['sha256']} mode={mode}"
    ok = code == 0 and identity in text and "OK (1 test)" in text and (
        "phase=fast_scroll" in text if mode == "gesture" else len(values) == count)
    return {"log": log.name, "exit_code": code, "timeout": code is None, "ok": ok,
            "elapsed_s": round(time.monotonic() - start, 3), "raster_ms": values}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("digest", type=str.lower)
    parser.add_argument("--test-digest", required=True, type=str.lower)
    parser.add_argument("report", type=Path)
    parser.add_argument("--samples", nargs="+", choices=SAMPLES, default=["paper.pdf"])
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--modes", nargs="+", choices=tuple(COUNTS))
    modes.add_argument("--gesture", action="store_true")
    args = parser.parse_args()
    if args.gesture:
        args.modes = ["gesture"]
    if not re.fullmatch("[0-9a-f]{64}", args.digest):
        parser.error("digest must be a candidate APK SHA-256")
    if len(set(args.samples)) != len(args.samples) or len(set(args.modes)) != len(args.modes):
        parser.error("duplicate samples or modes")
    if "gesture" in args.modes and (args.samples != ["paper.pdf"] or len(args.modes) != 1):
        parser.error("gesture runs separately, only on paper.pdf")
    if "protected.pdf" in args.samples and "miss" in args.modes:
        parser.error("Protected documents never use a persistent rendering cache; run warm/cold separately")

    args.report.mkdir(parents=True, exist_ok=False)
    summary = {"samples": args.samples, "modes": args.modes, "groups": [], "complete": False}

    def save():
        tmp = args.report / "summary.json.tmp"
        tmp.write_text(json.dumps(summary, indent=2) + "\n")
        tmp.replace(args.report / "summary.json")

    try:
        summary["device"] = device(args.digest)
        if summary["device"]["test_apk_sha256"] != args.test_digest:
            raise RuntimeError("Installed test APK does not match this batch")
        summary["fixtures"] = files = fixtures(args.samples)
        save()
        stage(files)
        for sample in args.samples:
            for mode in args.modes:
                group = {"sample": sample, "mode": mode, "attempts": [], "median_ms": None}
                summary["groups"].append(group)
                for index in range(5 if mode == "cold" else 1):
                    if device(args.digest) != summary["device"]:
                        raise RuntimeError("Handset or instrumentation APK changed")
                    require_space(files[sample]["bytes"])
                    attempt = measure(sample, files[sample], mode, index, args.report)
                    group["attempts"].append(attempt)
                    group["failed_attempts"] = sum(not a["ok"] for a in group["attempts"])
                    save()
                    print(sample, mode, index, attempt, flush=True)
                    if attempt["timeout"]:
                        raise RuntimeError("Timeout: check remote instrumentation before restarting")
                if mode != "gesture" and group["failed_attempts"] == 0:
                    times = [ms for attempt in group["attempts"] for ms in attempt["raster_ms"]]
                    group["reopen_ms"] = times[1:] if mode == "warm" else times
                    group["median_ms"] = statistics.median(group["reopen_ms"])
                    print(sample, mode, "median_ms", group["median_ms"], flush=True)
                save()
        summary["complete"] = True
    except (Exception, KeyboardInterrupt) as error:
        summary["error"] = repr(error)
        raise
    finally:
        save()
    return int(any(group["failed_attempts"] for group in summary["groups"]))


if __name__ == "__main__":
    raise SystemExit(main())
