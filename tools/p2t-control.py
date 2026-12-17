#!/usr/bin/env python3
"""Five uninstrumented process-cold controls on a named isolated emulator.

Requires an unlocked test emulator, matching debug APK and imported A00-large.pdf
visible on the shelf, at page 1, fit width. Host observations include adb and UI
sampling latency. They are diagnostic upper bounds, not the v2.1 timing gate.
"""
import argparse
import json
import os
from pathlib import Path
import re
import shlex
from statistics import median
import struct
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

from perf_capture import event


ROOT = Path(__file__).resolve().parents[1]
ADB = Path(os.environ.get("ANDROID_HOME") or Path.home() / "Library/Android/sdk") / "platform-tools/adb"
APP = "cn.yuegou.app"
TITLE = "A00-large.pdf"


class Rejected(Exception):
    """Only fixed failure codes are allowed in reports."""


def require(condition, reason):
    if not condition:
        raise Rejected(reason)


class Emulator:
    def __init__(self, serial):
        require(re.fullmatch(r"emulator-[0-9]+", serial), "invalid_emulator")
        self.adb = [ADB, "-s", serial]

    def call(self, *args, timeout=20):
        result = subprocess.run([*self.adb, *args], capture_output=True, timeout=timeout)
        require(result.returncode == 0, "adb_failed")
        return result.stdout

    def shell(self, *args, timeout=20):
        return self.call("shell", shlex.join(args), timeout=timeout).decode(errors="replace").strip()

    def verify(self, digest, row, full):
        require(any(self.shell("getprop", key) == "1" for key in ("ro.kernel.qemu", "ro.boot.qemu")),
                "not_emulator")
        api = self.shell("getprop", "ro.build.version.sdk")
        require(api.isdigit() and int(api) >= 26, "unsupported_api")
        path = re.fullmatch(r"package:(/[^\n]+\.apk)", self.shell("pm", "path", APP))
        require(path and self.shell("sha256sum", path[1]).startswith(digest + " "), "candidate_mismatch")
        source = "files/library/" + row["sha256"] + ".pdf"
        size = self.shell("run-as", APP, "stat", "-c", "%s:%F", source)
        require(size == str(row["bytes"]) + ":regular file", "fixture_not_imported")
        if full:
            sha = self.shell("run-as", APP, "sha256sum", source, timeout=180)
            require(sha.startswith(row["sha256"] + " "), "fixture_mismatch")
        return int(api)

    def foreground(self, pid):
        require(self.shell("pidof", APP) == pid, "process_changed")
        focus = self.shell("dumpsys", "window")
        require(re.search(r"mCurrentFocus=Window\{[^\n]* " + re.escape(APP) + r"/(?:cn\.yuegou\.app)?\.MainActivity\}", focus),
                "unexpected_focus")

    def tree(self):
        # Use the controlling terminal, never a dump file on device or host.
        raw = self.call("shell", "-tt", "uiautomator dump /dev/tty")
        start, end = raw.find(b"<hierarchy"), raw.find(b"</hierarchy>")
        if start < 0 or end < start:
            return None
        try:
            return ET.fromstring(raw[start:end + len(b"</hierarchy>")])
        except ET.ParseError:
            return None


def bounds(node):
    box = re.fullmatch(r"\[(\d+),(\d+)]\[(\d+),(\d+)]", node.get("bounds", ""))
    require(box, "invalid_bounds")
    left, top, right, bottom = map(int, box.groups())
    require(left < right and top < bottom, "empty_bounds")
    return left, top, right, bottom


def pdf_bounds(dev, pid):
    # Immersive AndroidView may have no UIAutomator root while chrome is hidden.
    # Resolve the actual View in this exact foreground activity, not arbitrary XML.
    top = dev.shell("dumpsys", "activity", "top")
    activity = re.search(r"(?m)^  ACTIVITY cn\.yuegou\.app/\.MainActivity .*?\bpid=" + re.escape(pid) + r"\b", top)
    if not activity:
        return None
    section = top[activity.end():].split("\n  ACTIVITY ", 1)[0]
    found = re.findall(r"(?m)^\s*cn\.yuegou\.engine\.PdfView\{\S+ V\S* \S+ 0,0-(\d+),(\d+)\b", section)
    require(len(found) <= 1, "ambiguous_reader")
    if found:
        w, h = map(int, found[0])
        if w > 0 and h > 0:
            return 0, 0, w, h
    return None


def find(tree):
    if tree is None:
        return None
    matches = set()
    parents = {child: node for node in tree.iter() for child in node}
    for node in tree.iter("node"):
        if node.get("package") != APP:
            continue
        label = node.get("content-desc", "")
        if label in ("继续阅读：" + TITLE, "打开：" + TITLE) or node.get("text") == TITLE:
            while node is not None and node.get("clickable") != "true":
                node = parents.get(node)
            if node is not None and node.get("package") == APP and node.get("enabled") == "true":
                matches.add(bounds(node))
    require(len(matches) <= 1, "ambiguous_target")
    return next(iter(matches), None)


def visible(dev, pid, reader=False):
    deadline = time.monotonic() + 30
    while time.monotonic() < deadline:
        box = pdf_bounds(dev, pid) if reader else find(dev.tree())
        dev.foreground(pid)
        if box:
            return box
        time.sleep(.1)
    raise Rejected("reader_not_visible" if reader else "shelf_not_actionable")


def raster(raw, box):
    # Android screencap raw RGBA/RGBX: 12-byte header (+ dataspace on newer APIs).
    require(len(raw) >= 12, "no_pixels")
    width, height, fmt = struct.unpack_from("<III", raw)
    offset = len(raw) - width * height * 4
    require(fmt in (1, 2) and offset in (12, 16), "unsupported_pixels")
    left, top, right, bottom = box
    require(0 <= left < right <= width and 0 <= top < bottom <= height, "offscreen")
    w = right - left
    h = min(bottom - top, w * 792 // 612)
    color = contrast = 0
    for y in range(8, 388, 3):
        row = offset + 4 * ((top + y * h // 396) * width + left)
        for x in range(6, 301, 2):
            pixel = row + 4 * (x * w // 306)
            blue = raw[pixel + 2]
            color += abs(blue - raw[pixel]) > 10
            contrast += abs(blue - raw[row + 4 * ((x - 2) * w // 306) + 2]) > 35
    return color > 2000 and contrast > 100


def tap(dev, pid, box, record=None):
    dev.foreground(pid)
    l, t, r, b = box
    if record:
        record("tap")
    dev.shell("input", "tap", str((l + r) // 2), str((t + b) // 2))


def control(dev, record):
    dev.shell("am", "force-stop", APP)
    record("launch")
    dev.shell("am", "start", "-W", "-n", APP + "/.MainActivity", timeout=40)
    pid = dev.shell("pidof", APP)
    require(pid.isdigit(), "missing_pid")
    record("started", pid=int(pid))
    target = visible(dev, pid)
    record("actionable")
    tap(dev, pid, target, record)
    area = visible(dev, pid, reader=True)
    record("reader")
    deadline = time.monotonic() + 90
    while time.monotonic() < deadline:
        dev.foreground(pid)
        if raster(dev.call("exec-out", "screencap"), area):
            record("pixels")
            break
        time.sleep(.25)
    else:
        raise Rejected("missing_raster")
    # Do not accept a random colorful picture, another page, or a placeholder.
    tap(dev, pid, area)
    tree = dev.tree()
    require(tree is not None and pdf_bounds(dev, pid) == area, "changed_reader")
    labels = {n.get("text") for n in tree.iter("node") if n.get("package") == APP}
    require({TITLE, "1 / 254", "返回书架"} <= labels, "wrong_document_or_page")
    record("verified")
    dev.foreground(pid)
    record("back")
    dev.shell("input", "keyevent", "KEYCODE_BACK")
    visible(dev, pid)
    record("returned")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("digest", type=str.lower)
    parser.add_argument("report", type=Path)
    parser.add_argument("--emulator", required=True, help="isolated test emulator-NNNN only")
    args = parser.parse_args()
    if not re.fullmatch("[0-9a-f]{64}", args.digest) or not re.fullmatch(r"emulator-[0-9]+", args.emulator):
        parser.error("Expected a candidate SHA-256 and named isolated emulator")
    dev = Emulator(args.emulator)
    row, = [r for r in json.loads((ROOT / "docs/v2/A00-v2.1.json").read_text()) if r["file"] == "build/a00/large.pdf"]
    args.report.mkdir(parents=True, exist_ok=False)
    summary = dict(apk_sha256=args.digest, sample_sha256=row["sha256"], emulator=args.emulator,
                   diagnostic_only=True, instrumented=False, attempts=[], complete=False)
    with (args.report / "events.jsonl").open("x", buffering=1) as log:
        for index in range(5):
            result = dict(attempt=uuid.uuid4().hex, ok=False, phases={})
            summary["attempts"].append(result)

            def record(phase, **fields):
                now = time.monotonic_ns()
                result["phases"][phase] = now
                result.update(fields)
                print(json.dumps(dict(attempt=result["attempt"], host_ns=now, phase=phase, **fields)), file=log)

            since = None
            try:
                record("verify", apk_sha256=args.digest)
                api = dev.verify(args.digest, row, full=index == 0)
                require(summary.setdefault("api", api) == api, "changed_device")
                since = dev.shell("date", "+%s.%3N")
                require(re.fullmatch(r"\d+\.\d{3}", since), "missing_clock")
                control(dev, record)
                phases = result["phases"]
                result["observed_ms"] = {key: (phases[end] - phases[start]) / 1e6 for key, start, end in (
                    ("launch_to_actionable", "launch", "actionable"),
                    ("tap_to_pixels", "tap", "pixels"),
                    ("back_to_actionable", "back", "returned"))}
                record("ok", ok=True)
            except (Rejected, subprocess.SubprocessError, OSError) as exc:
                record("failed", reason=str(exc) if isinstance(exc, Rejected) else "command_failed")
            if "launch" not in result["phases"]:
                break
            pids = set()
            try:
                lines = dev.shell("logcat", "-d", "-b", "events", "-b", "crash", "-v", "threadtime",
                                  "-T", since, "am_proc_start:I", "am_proc_died:I", "am_kill:I",
                                  "am_crash:I", "libc:F", "*:S")
                result["process_events"] = [safe for line in lines.splitlines() if (safe := event(line, pids))]
            except (Rejected, subprocess.SubprocessError, OSError):
                result["process_events"] = None
    attempts = summary["attempts"]
    summary["failed"] = sum(not a["ok"] for a in attempts)
    summary["complete"] = len(attempts) == 5 and not summary["failed"]
    if summary["complete"]:
        summary["median_observed_ms"] = {
            key: median(a["observed_ms"][key] for a in attempts) for key in attempts[0]["observed_ms"]}
    (args.report / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    return 0 if summary["complete"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
