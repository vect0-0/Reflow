"""Strict adb install and AndroidJUnitRunner event checks shared by device suites."""
import json
from pathlib import Path
import re
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
SPECIAL = {
    "cn.yuegou.app.StageRegistrationUi": "pdf-stage-roundtrip.py",
    "cn.yuegou.app.StageReimportUi": "pdf-stage-roundtrip.py",
}
STATUS = {"0": "passed", "-1": "error", "-2": "failed", "-3": "ignored", "-4": "assumption"}


def plan(module, selector=None):
    if selector and "," in selector:
        selections = selector.split(",")
        if not all(selections):
            raise ValueError("Empty test selector")
        return set().union(*(plan(module, item) for item in selections))
    # Use the source checkout, not the installed APK, as the independent test inventory.
    # Current suites have one non-parameterized JUnit 4 class per file. Fail closed
    # if a new test uses a different declaration style.
    expected = set()
    for source in (ROOT / module / "src/androidTest").rglob("*"):
        if source.suffix not in {".java", ".kt"}:
            continue
        code = source.read_text(encoding="utf-8")
        tests = re.findall(r"@Test\b(?:\([^)]*\))?\s+(?:fun|public\s+void)\s+(\w+)\s*\(", code)
        if len(tests) != len(re.findall(r"@Test\b", code)):
            raise ValueError(f"Unsupported JUnit declaration in {source}")
        if not tests:
            continue
        name = re.search(r"^package\s+([\w.]+)", code, re.M)[1] + "." + source.stem
        for test in tests:
            case = f"{name}#{test}"
            if selector in (case, name) or (not selector and name not in SPECIAL):
                if case in expected:
                    raise ValueError(f"Duplicate test: {case}")
                expected.add(case)
    if not expected:
        raise ValueError(f"No tests planned for {module}: {selector}")
    return expected


def installed(output, exit_code):
    return (exit_code == 0 and output.strip().splitlines()[-1:] == ["Success"]
            and not re.search(r"Failure|INSTALL_FAILED|error:", output, re.I))


def capture(adb, args, log, timeout):
    try:
        result = subprocess.run([*adb, *map(str, args)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                timeout=timeout)
        raw, code = result.stdout, result.returncode
    except subprocess.TimeoutExpired as exc:
        raw, code = (exc.stdout or b"") + b"\nTIMEOUT\n", 124
    log.write_bytes(raw)
    return raw.decode(errors="replace"), code


def install(adb, apk, report, prefix=""):
    log = report / f"{prefix}{apk.name}.install.txt"
    output, code = capture(adb, ["install", "-r", "-t", apk], log, 180)
    if not installed(output, code):
        raise SystemExit(f"Install failed (adb {code}): {log}")


def parse(raw, expected, exit_code=0):
    cases, fields, active, errors = {}, {}, set(), []
    total = len(expected)
    if exit_code or not expected:
        errors.append("adb failed or empty test plan")
    for line in raw.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            key, _, value = line[24:].partition("=")
            if key in ("class", "test", "numtests"):
                if key in fields:
                    errors.append("duplicate field: " + key)
                fields[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            case = fields.get("class", "") + "#" + fields.get("test", "")
            code = line.split(": ", 1)[1]
            if fields.get("numtests") != str(total):
                errors.append("runner count differs from plan")
            fields.clear()
            if code == "1":
                if case in cases or case in active:
                    errors.append("duplicate start: " + case)
                active.add(case)
            else:
                if case not in active or code not in STATUS:
                    errors.append("unexpected end: " + case)
                active.discard(case)
                cases[case] = STATUS.get(code, "error")
        elif line.startswith(("INSTRUMENTATION_FAILED", "INSTRUMENTATION_ABORTED",
                              "INSTRUMENTATION_RESULT: shortMsg", "INSTRUMENTATION_RESULT: longMsg")):
            errors.append("instrumentation did not complete")
    if fields or active or set(cases) != expected:
        errors.append("missing, extra or incomplete test events")
    if (not raw.rstrip().endswith("INSTRUMENTATION_CODE: -1")
            or raw.count("INSTRUMENTATION_CODE:") != 1
            or not re.search(r"^INSTRUMENTATION_RESULT: stream=", raw, re.M)
            or re.findall(r"^OK \((\d+) tests?\)\r?$", raw, re.M) != [str(total)]):
        errors.append("invalid final result")
    counts = {status: list(cases.values()).count(status) for status in STATUS.values()}
    return {"ok": not errors and counts["passed"] == total, "exit_code": exit_code,
            "planned": total, "passed_tests": counts["passed"], "counts": counts, "cases": cases,
            "missing": sorted(expected - cases.keys()), "unexpected": sorted(cases.keys() - expected),
            "errors": sorted(set(errors))}


def run(adb, module, log, selector=None, extra=(), timeout=1200):
    expected = plan(module, selector)
    args = ["shell", "am", "instrument", "-w", "-r"]
    if selector:
        args.extend(["-e", "class", selector])
    elif module == "app":
        args.extend(["-e", "notClass", ",".join(SPECIAL)])
    args.extend(extra)
    args.append(f"cn.yuegou.{module}.test/androidx.test.runner.AndroidJUnitRunner")
    started = time.monotonic()
    raw, code = capture(adb, args, log, timeout)
    result = parse(raw, expected, code)
    result["elapsed_s"] = round(time.monotonic() - started, 3)
    log.with_suffix(".json").write_text(json.dumps(result, indent=2) + "\n")
    print(f"{module}: {result['counts']} ok={result['ok']} ({log})", flush=True)
    return result
