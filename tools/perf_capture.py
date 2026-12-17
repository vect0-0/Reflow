"""Stream only synthetic counters and process-scoped failure categories to disk."""
import re
import subprocess
import threading
import time
import uuid

from perf_report import probe_log


APP = "cn.yuegou.app"


def event(line, pids):
    # Android 8-10 event log; never forward a message, path, or an arbitrary kill reason.
    match = re.search(r"\b(am_proc_start|am_crash|am_kill|am_proc_died)\s*:\s*\[([^\]]+)]", line)
    if match:
        tag, data = match.groups()
        parts = [s.strip() for s in data.split(",")]
        if len(parts) < 3 or not parts[1].isdigit():
            return
        pid = int(parts[1])
        name = 3 if tag == "am_proc_start" else 2
        if len(parts) <= name or parts[name] not in (APP, APP + ".test"):
            return
        if tag == "am_proc_start":
            pids.add(pid)
            return f"pid={pid} event=start"
        if pid not in pids:
            return
        if tag == "am_proc_died":
            pids.remove(pid)
            return f"pid={pid} event=died"
        if tag == "am_crash":
            kind = parts[4] if len(parts) > 4 else ""
            if kind == "Native crash":
                return f"pid={pid} event=native"
            if re.fullmatch(r"[\w.$]+(?:Error|Exception)", kind):
                return f"pid={pid} event=java exception={kind}"
            return f"pid={pid} event=crash_unknown"
        reason = parts[4].lower() if len(parts) > 4 else ""
        category = next((label for word, label in (
            ("instrument", "instrumentation_stop"), ("low memory", "memory_pressure"),
            ("cached", "system_cached"), ("excessive", "system_excessive"),
            ("empty", "system_empty"), ("stop", "force_stop")) if word in reason), "unknown")
        return f"pid={pid} event=kill reason={category}"
    signal = re.search(r"\b(\d+)\s+\d+\s+F\s+libc\s*:\s*Fatal signal (\d+)\b", line)
    if signal and int(signal[1]) in pids:
        return f"pid={signal[1]} event=native signal={signal[2]}"


def capture(adb, command, log, digest, test_digest, timeout=900):
    attempt = uuid.uuid4().hex
    lock = threading.Lock()
    pids = set()
    with log.open("x", buffering=1) as output:
        def write(value):
            with lock:
                output.write(f"host_ns={time.monotonic_ns()} attempt={attempt}\n{value}\n")

        write(f"event=launch apk={digest} test_apk={test_digest}")
        # Keep only records from this attempt's target process, not logcat text.
        def stream(proc, decode):
            with proc.stdout:
                for line in proc.stdout:
                    item = decode(line)
                    if item:
                        write(item.rstrip())

        def start(argv, decode):
            proc = subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                    text=True, errors="replace")
            thread = threading.Thread(target=stream, args=(proc, decode), daemon=True)
            thread.start()
            return proc, thread

        def stop(proc, thread):
            if proc.poll() is None:
                proc.kill()
            proc.wait()
            thread.join()

        now = subprocess.check_output([*adb, "shell", "date", "+%s.%3N"], text=True, timeout=10).strip()
        if not re.fullmatch(r"\d+\.\d{3}", now):
            # Old toybox doesn't implement %3N. This clock only selects the
            # logcat tail; elapsed times come from the monotonic clocks.
            seconds = subprocess.check_output([*adb, "shell", "date", "+%s"], text=True, timeout=10).strip()
            if not seconds.isdigit():
                raise RuntimeError("Device clock unavailable")
            now = seconds + ".000"
        monitor = start([*adb, "logcat", "-b", "events", "-b", "crash", "-v", "threadtime",
                         "-T", now, "am_proc_start:I", "am_proc_died:I", "am_kill:I", "am_crash:I",
                         "libc:F", "*:S"], lambda line: event(line, pids))
        try:
            crashed = threading.Event()

            def status(line):
                safe = probe_log(line).strip()
                if safe == "runner=process_crashed":
                    crashed.set()
                pid = re.match(r"^probe_pid=(\d+)\b", safe)
                if pid:
                    pids.add(int(pid[1]))
                return safe

            proc, thread = start(command, status)
            try:
                deadline = time.monotonic() + timeout
                while True:
                    try:
                        code = proc.wait(timeout=1)
                        break
                    except subprocess.TimeoutExpired:
                        # On API 26 the runner can report a crash but never close stdout.
                        if crashed.is_set():
                            code = 1
                            write("event=crash_reported")
                            break
                        if time.monotonic() >= deadline:
                            code = None
                            write("event=host_timeout")
                            break
            finally:
                stop(proc, thread)
            write(f"event=runner_exit code={code}")
            if code != 0 or not pids:
                time.sleep(.25)
        finally:
            failed = monitor[0].poll() is not None
            stop(*monitor)
            if failed:
                write("event=monitor_failed")
    return code, log.read_text(), attempt
