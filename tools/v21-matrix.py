"""A00: one authorized USB DVC-AN20, or an explicitly selected isolated emulator."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import time
from perf_report import parse_gestures, parse_runs, summarize
from perf_capture import capture


ROOT = Path(__file__).resolve().parents[1]
ADB = Path(os.environ.get("ANDROID_HOME", Path.home() / "Library/Android/sdk")) / "platform-tools/adb"
APP = "cn.yuegou.app"
CACHE = "cache/v21-measure"
SAMPLES = ("paper.pdf", "pages.pdf", "mixed.pdf", "large.pdf", "scan.pdf",
           "protected.pdf", "record.txt", "readme.md", "long.txt", "article.html")
COUNTS = {"warm": 6, "cold": 1, "miss": 5, "gesture": 1, "interaction": 5, "stability": 30, "startup": 1,
          "conversion": 1}
TARGET = ["-d"]


def shell(*args):
    return subprocess.check_output([ADB, *TARGET, "shell", shlex.join(args)],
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
    isolated = TARGET[0] == "-s"
    selected = (shell("getprop", "ro.kernel.qemu") == "1" or shell("getprop", "ro.boot.qemu") == "1"
                if isolated else model == "DVC-AN20")
    if not selected or apk_sha(APP) != digest:
        raise RuntimeError("Device or candidate SHA-256 mismatch")
    return {"model": model, "api": shell("getprop", "ro.build.version.sdk"), "emulator": isolated,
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
            subprocess.run([ADB, *TARGET, "shell", "-T", "run-as", APP, "dd", "bs=65536", "of=" + tmp],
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


def measure(sample, row, mode, index, args):
    count = COUNTS[mode]
    log = args.report / f"{sample}-{mode}-{index}.txt"
    shell("input", "keyevent", "KEYCODE_WAKEUP")
    policy = shell("dumpsys", "window", "policy")
    if "showing=true" in policy and "secure=false" in policy:
        shell("wm", "dismiss-keyguard")
    command = [ADB, *TARGET, "shell", "am", "instrument", "-w",
               "-e", "probe", args.probe,
               "-e", "isolated", "yes" if args.emulator else "no",
               "-e", "strict", "yes" if args.strict else "no",
               "-e", "landscape", "yes" if args.landscape else "no",
               "-e", "stageHandset", "paper", "-e", "sample", sample,
               "-e", "mode", mode, "-e", "count", str(count),
               "-e", "fixtureHash", row["sha256"], "-e", "fixtureBytes", str(row["bytes"]),
               "-e", "class", APP + ".StageRegistrationUi",
               APP + ".test/androidx.test.runner.AndroidJUnitRunner"]
    start = time.monotonic()
    trace = log.with_suffix(".pftrace")
    recorder = None
    issues = []
    if args.trace:
        config = ('buffers: { size_kb: 8192 fill_policy: RING_BUFFER }\n'
                  'data_sources: { config { name: "linux.ftrace" ftrace_config { '
                  'ftrace_events: "ftrace/print" atrace_apps: "cn.yuegou.app" } } }\n'
                  f'duration_ms: {args.trace * 1000}\n')
        with trace.open("xb") as out:
            recorder = subprocess.Popen([ADB, *TARGET, "shell", "-T", "perfetto", "--txt", "-c", "-", "-o", "-"],
                                        stdin=subprocess.PIPE, stdout=out)
        recorder.stdin.write(config.encode())
        recorder.stdin.close()
        time.sleep(1)
    try:
        code, text, attempt = capture([ADB, *TARGET], command, log, args.digest, args.test_digest)
        if "event=monitor_failed" in text:
            issues.append("monitor_failed")
    finally:
        if recorder:
            try:
                if recorder.wait(timeout=args.trace + 15):
                    issues.append("perfetto_failed")
            except subprocess.TimeoutExpired:
                recorder.kill()
                recorder.wait()
                issues.append("perfetto_timeout")
    values = [int(ms) for ms in re.findall(r"\braster_ms=(\d+)\b", text)]
    identity = f"verified_sample={sample} fixture_sha256={row['sha256']} mode={mode}"
    phases = None
    expected_runs = count
    if mode == "startup":
        rows = [{"outcome": "ok", "process_to_shelf_ms": int(ms)} for ms in re.findall(r"\bprocess_to_shelf_ms=(\d+)", text)]
        if len(rows) != count or any(r["process_to_shelf_ms"] <= 0 for r in rows):
            issues.append("startup_missing")
    elif mode == "conversion":
        rows = [{k: int(v) if v.lstrip("-").isdigit() else v for k, v in
                 (pair.split("=", 1) for pair in line.split())}
                for line in text.splitlines() if line.startswith("conversion=")]
        expected = ["pdf_100", "pdf_1000", "pdf_10000"] if sample == "pages.pdf" else ["cancel", "text_pdf"]
        expected_runs = len(expected)
        if (identity not in text or "source_verified=true" not in text or
                [row["conversion"] for row in rows] != expected or any(row.get("outcome") != "ok" for row in rows)):
            issues.append("conversion_incomplete")
        for r in rows:
            name = r["conversion"]
            if (not all(isinstance(r.get(key), int) for key in ("elapsed_ms", "output_bytes", "pss_count",
                    "sampled_peak_pss_kb", "sampled_data_delta_bytes")) or r["elapsed_ms"] <= 0 or
                    r["pss_count"] <= 0 or r["sampled_peak_pss_kb"] <= 0):
                issues.append("missing_conversion_metrics:" + name)
            if name == "cancel":
                if not isinstance(r.get("cancel_us"), int) or r["cancel_us"] < 0 or r.get("output_bytes") != 0:
                    issues.append("missing_cancel")
            elif (not isinstance(r.get("pages"), int) or r["pages"] <= 0 or
                  not isinstance(r.get("output_bytes"), int) or r["output_bytes"] <= 0):
                issues.append("missing_conversion_output:" + name)
            elif name.startswith("pdf_") and (name != f"pdf_{r['pages']}" or
                                              r.get("passes") != 1 or r.get("visited") != r["pages"]):
                issues.append("page_traversal:" + name)
    else:
        rows, missing = parse_runs(text, sample, mode, count, args.strict)
        issues.extend(missing)
        if identity not in text or len(values) != count:
            issues.append("identity_or_pixels")
        if mode == "gesture":
            phases, missing = parse_gestures(text)
            issues.extend(missing)
            if f"landscape={str(args.landscape).lower()}" not in text.splitlines():
                issues.append("missing_orientation")
    if recorder:
        data = trace.read_bytes()
        if not data.startswith(b"\n") or not rows or any(
                ("yg:" + str(row.get("open_id")) + ":click").encode() not in data for row in rows):
            issues.append("perfetto_missing_open")
    if code is None:
        issues.append("timeout")
    if (code != 0 or text.splitlines().count("OK (1 test)") != 1 or
            "FAILURES!!!" in text or "runner=process_crashed" in text):
        issues.append("runner_incomplete")
    ok = not issues
    imports = [int(ms) for ms in re.findall(r"^import_ms=(\d+)$", text, re.MULTILINE)]
    first_open = values[0] if mode == "warm" and len(imports) == 1 and values else None
    return {"log": log.name, "attempt": attempt, "exit_code": code, "timeout": code is None, "ok": ok,
            "capture_ok": ok, "expected_runs": expected_runs, "gesture_phases": phases,
            "issues": issues, "runs": rows, "trace": trace.name if recorder else None,
            "import_ms": imports[0] if len(imports) == 1 else None, "first_open_ms": first_open,
            "elapsed_s": round(time.monotonic() - start, 3), "raster_ms": values}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("digest", type=str.lower)
    parser.add_argument("--test-digest", required=True, type=str.lower)
    parser.add_argument("report", type=Path)
    parser.add_argument("--emulator", help="isolated emulator-NNNN; never selects another device")
    parser.add_argument("--trace", metavar="SECONDS", type=int, help="separate diagnostic Perfetto capture per attempt")
    parser.add_argument("--strict", action="store_true", help="separate StrictMode diagnostic, API 28+")
    parser.add_argument("--probe", choices=("legacy", "layout", "compare"), default="legacy")
    parser.add_argument("--cold-groups", type=int, choices=(1, 3), default=1)
    parser.add_argument("--landscape", action="store_true", help="temporarily rotate the reader for --gesture")
    parser.add_argument("--samples", nargs="+", choices=SAMPLES, default=["paper.pdf"])
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--modes", nargs="+", choices=tuple(COUNTS))
    modes.add_argument("--gesture", action="store_true")
    args = parser.parse_args()
    if args.gesture:
        args.modes = ["gesture"]
    if args.cold_groups != 1 and args.modes != ["cold"]:
        parser.error("Run multiple cold groups separately")
    if args.probe != "legacy" and any(s.endswith(".pdf") for s in args.samples):
        parser.error("Layout probe is text-only")
    if args.landscape and args.modes != ["gesture"]:
        parser.error("--landscape is for --gesture only")
    if args.emulator is not None:
        if not re.fullmatch(r"emulator-\d+", args.emulator):
            parser.error("--emulator requires an isolated emulator-NNNN")
        TARGET[:] = ["-s", args.emulator]
    if args.trace is not None and (not 5 <= args.trace <= 600 or "startup" in args.modes):
        parser.error("Perfetto requires 5..600 seconds and a document-open mode")
    if not all(re.fullmatch("[0-9a-f]{64}", s) for s in (args.digest, args.test_digest)):
        parser.error("digest must be a candidate APK SHA-256")
    if len(set(args.samples)) != len(args.samples) or len(set(args.modes)) != len(args.modes):
        parser.error("duplicate samples or modes")
    if "gesture" in args.modes and (args.samples != ["paper.pdf"] or len(args.modes) != 1):
        parser.error("gesture runs separately, only on paper.pdf")
    if "protected.pdf" in args.samples and "miss" in args.modes:
        parser.error("Protected documents never use a persistent rendering cache; run warm/cold separately")
    if "interaction" in args.modes and any(s not in ("paper.pdf", "record.txt", "readme.md", "article.html")
                                           for s in args.samples):
        parser.error("interaction needs a known first hit on paper.pdf, record.txt, readme.md or article.html")
    if "startup" in args.modes and (args.samples != ["paper.pdf"] or len(args.modes) != 1 or args.strict):
        parser.error("startup runs separately after preparing a populated shelf")
    if "conversion" in args.modes and (len(args.modes) != 1 or args.strict or args.trace or
            any(s not in ("pages.pdf", "record.txt", "readme.md", "long.txt") for s in args.samples)):
        parser.error("conversion runs separately on pages.pdf, long.txt, readme.md or record.txt")

    args.report.mkdir(parents=True, exist_ok=False)
    summary = {"samples": args.samples, "modes": args.modes, "groups": [], "complete": False,
               "trace_seconds": args.trace, "strict": args.strict, "pss_period_ms": 200, "landscape": args.landscape,
               "probe": args.probe, "cold_groups": args.cold_groups,
               "diagnostic_only": bool(args.trace or args.strict or args.emulator or args.probe != "legacy")}

    def save():
        tmp = args.report / "summary.json.tmp"
        tmp.write_text(json.dumps(summary, indent=2) + "\n")
        tmp.replace(args.report / "summary.json")

    try:
        summary["device"] = device(args.digest)
        api = int(summary["device"]["api"])
        if (args.strict and api < 28) or (args.trace and api < 29):
            parser.error("StrictMode listener needs API 28+, Perfetto needs API 29+")
        if summary["device"]["test_apk_sha256"] != args.test_digest:
            raise RuntimeError("Installed test APK does not match this batch")
        summary["fixtures"] = files = fixtures(args.samples)
        save()
        if "startup" not in args.modes:
            stage(files)
        for sample in args.samples:
            for batch, mode in enumerate(args.modes * args.cold_groups):
                group = {"sample": sample, "mode": mode, "batch": batch, "attempts": [], "median_ms": None,
                         "diagnostic_only": summary["diagnostic_only"]}
                summary["groups"].append(group)
                for index in range(5 if mode in ("cold", "startup") else 1):
                    if device(args.digest) != summary["device"]:
                        raise RuntimeError("Handset or instrumentation APK changed")
                    require_space(files[sample]["bytes"])
                    attempt = measure(sample, files[sample], mode, index + (batch * 5 if args.cold_groups > 1 else 0), args)
                    group["attempts"].append(attempt)
                    summarize(group)
                    save()
                    print(sample, mode, index, {k: v for k, v in attempt.items() if k != "runs"}, flush=True)
                    if attempt["timeout"]:
                        raise RuntimeError("Timeout: check remote instrumentation before restarting")
                if group["median_ms"] is not None:
                    print(sample, mode, "median_ms", group["median_ms"], "timing_gate", group["timing_gate"], flush=True)
                if "median_submit_to_pixels_ms" in group:
                    print(sample, mode, "median_submit_to_pixels_ms", group["median_submit_to_pixels_ms"], flush=True)
                save()
        summary["complete"] = True
    except (Exception, KeyboardInterrupt) as error:
        summary["error"] = type(error).__name__
        raise
    finally:
        summary["capture_ok"] = summary["complete"] and all(g["capture_ok"] for g in summary["groups"])
        summary["timing_exceeded"] = [g["sample"] for g in summary["groups"] if g.get("timing_gate") == "exceeded"]
        save()
    return int(not summary["capture_ok"] or bool(summary["timing_exceeded"]))


if __name__ == "__main__":
    raise SystemExit(main())
