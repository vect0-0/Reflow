"""Parse synthetic A00 counters only. Never persist unrestricted runner or exception text."""
import math
import re
import statistics

TARGET_MS = {"paper.pdf": 300, "large.pdf": 500, "pages.pdf": 500,
             "record.txt": 200, "readme.md": 300, "article.html": 300}


def parse_gestures(text):
    phases = {}
    issues = []
    counts = ("window_frames", "over_refresh_budget", "missed_reports", "pss_count", "sampled_peak_pss_kb")
    timings = ("seconds", "observed_fps", "over_percent", "p95_ms", "max_ms")
    expected = {"pinch", "edges", "fast_scroll"}
    for line in text.splitlines():
        if not line.startswith("phase="):
            continue
        name = line.split()[0].partition("=")[2]
        if name not in expected or name in phases:
            issues.append("unexpected_or_duplicate_phase:" + name)
            continue
        try:
            pairs = [s.split("=", 1) for s in line.split()]
            fields = dict(pairs)
            metrics = {k: int(fields[k]) for k in counts}
            metrics.update({k: float(fields[k]) for k in timings})
            frames = metrics["window_frames"]
            over = metrics["over_refresh_budget"]
            duration = metrics["seconds"]
            if (len(fields) != len(pairs) or any(not math.isfinite(n) or n < 0 for n in metrics.values())
                    or not frames or not duration or over > frames or metrics["p95_ms"] > metrics["max_ms"]
                    or not metrics["pss_count"] or not metrics["sampled_peak_pss_kb"]
                    or (name == "fast_scroll" and duration < 30)
                    or not math.isclose(over * 100 / frames, metrics["over_percent"], abs_tol=.001)
                    or not math.isclose(frames / duration, metrics["observed_fps"], abs_tol=.001)):
                raise ValueError
            phases[name] = metrics
        except (ValueError, KeyError, OverflowError):
            issues.append("invalid_phase:" + name)
    issues.extend("missing_phase:" + k for k in sorted(expected - phases.keys()))
    return phases, issues


def probe_log(raw):
    records = []
    for line in raw.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: a00="):
            records.append(line.partition("INSTRUMENTATION_STATUS: a00=")[2])
        elif re.fullmatch(r"OK \(1 test\)|FAILURES!!!|INSTRUMENTATION_CODE: -?\d+", line):
            records.append(line)
        elif "Process crashed" in line:
            records.append("runner=process_crashed")
        elif match := re.match(r"(?:.*stack=)?([\w.$]+(?:Exception|Error))\b", line):
            records.append("runner=" + match[1])
    return "\n".join(records) + "\n"


def parse_runs(text, sample, mode, count, strict=False):
    rows = {}
    errors = []
    for line in text.splitlines():
        if not line.startswith("run="):
            continue
        pairs = [pair.split("=", 1) for pair in line.split() if "=" in pair]
        data = dict(pairs)
        if len(pairs) != len(data):
            errors.append("duplicate_field")
        if not data["run"].isdigit():
            errors.append("invalid_run")
            continue
        fields = rows.setdefault(int(data.pop("run")), {})
        if "retention" in data:
            state = data.pop("retention")
            data = {f"{state}_{key}": value for key, value in data.items()}
        for name, value in data.items():
            if name == "pss_ms_kb":
                samples = fields.setdefault(name, [])
                if not re.fullmatch(r"\d+:\d+(,\d+:\d+)*", value):
                    errors.append("invalid_samples")
                else:
                    samples.extend([int(t), int(kb)] for t, kb in re.findall(r"(\d+):(\d+)", value))
                continue
            value = int(value) if value.isdigit() else value
            if name in fields and (name != "open_id" or fields[name] != value):
                errors.append("duplicate:" + name)
            fields[name] = value
    if set(rows) != set(range(count)):
        errors.append("run_sequence")
    if len({r.get("open_id") for r in rows.values()}) != count:
        errors.append("open_id_sequence")
    required = {"open_id", "click_us", "raster_ms", "readable_us", "pixel_copy_us", "probe_scan_us",
                "pixel_copy_count", "pixel_confirm_lag_us", "prompt_and_input_ms",
                "probe_verify_us", "reader_us", "parse_us", "layout_us", "db_us", "validate_us",
                "return_ms", "sampled_peak_pss_kb", "pss_count", "settled_pss_kb", "heap_bytes",
                "native_bytes", "threads", "fds", "bytes_allocated", "gc_count", "gc_time"}
    if strict:
        required.update(["main_disk_reads", "main_disk_writes"])
    if sample == "protected.pdf":
        required.update(["unlock_us", "unlock_done_us"])
    else:
        required.add("index_us")
    if mode == "interaction":
        required.update(["first_hit_ms", "toolbar_ms"])
    if mode == "gesture":
        required.update(("hd_us", "hd_draw_us", "hd_id", "hd_page", "hd_viewport", "hd_initial_missing",
                         "hd_missing", "hd_up_ns", "hd_stable_ns", "hd_draw_ns", "hd_commit_ns",
                         "hd_seal_ns", "hd_restore_ns"))
    for i, row in rows.items():
        missing = {k for k in required if not isinstance(row.get(k), int)}
        if row.get("outcome") != "ok":
            missing.add("outcome")
        if mode == "gesture" and not missing:
            timeline = [row[f"hd_{k}_ns"] for k in ("up", "stable", "draw", "commit", "seal", "restore")]
            if (row.get("hd_status") != "committed" or row["hd_missing"] != 0 or
                    timeline != sorted(timeline) or row["hd_us"] != (timeline[3] - timeline[0]) // 1000 or
                    row["hd_draw_us"] != (timeline[2] - timeline[0]) // 1000):
                missing.add("hd_timeline")
        if not {"readable_us", "raster_ms", "prompt_and_input_ms"} & missing:
            # Includes timer quantization and probe bookends; never subtract from raster_ms.
            row["timer_delta_ms"] = row["readable_us"] / 1000 - row["raster_ms"] - row["prompt_and_input_ms"]
        for key in ("open_id", "raster_ms", "settled_pss_kb", "pss_count", "pixel_copy_count", "fds", "threads"):
            if not row.get(key):
                missing.add(key)
        samples = row.get("pss_ms_kb", [])
        if (not samples or len(samples) != row.get("pss_count") or min(kb for _, kb in samples) <= 0
                or any(a[0] > b[0] for a, b in zip(samples, samples[1:]))
                or max(kb for _, kb in samples) != row.get("sampled_peak_pss_kb")):
            missing.add("pss_ms_kb")
        if sample != "protected.pdf":
            for key in (["index", "preview"] if sample.endswith(".pdf") else ["index"]):
                counts = [row.get(f"{key}_{s}_count", 0) for s in ("hit", "miss")]
                if not all(isinstance(v, int) for v in counts) or not any(counts):
                    missing.add(key + "_cache_status")
                if mode == "miss" and not row.get(key + "_miss_count"):
                    missing.add(key + "_miss")
            if mode == "warm" and i > 0 and (not row.get("index_hit_count") or row.get("index_miss_count")):
                missing.add("index_hit")
        elif not {"unlock_us", "unlock_done_us", "readable_us"} & missing:
            elapsed = row["readable_us"] - row["unlock_done_us"]
            if elapsed > 0 and 0 < row["unlock_us"] <= row["unlock_done_us"]:
                row["unlocked_to_pixels_us"] = elapsed
                if "raster_ms" not in missing:
                    row["submit_to_pixels_ms"] = row["raster_ms"]
            else:
                missing.add("unlocked_to_pixels_us")
        if missing:
            errors.append(str(i) + ":" + ",".join(sorted(missing)))
    return [dict(run=i, **r) for i, r in sorted(rows.items())], errors


def summarize(group):
    mode = group["mode"]
    attempts = group["attempts"]
    sample = group.get("sample")
    target = TARGET_MS.get(sample) if mode == "warm" else None
    group["target_ms"] = target
    group["timing_gate"] = "unverified" if target else "not_applicable"
    group["capture_ok"] = False
    group["failed_attempts"] = sum(not a["ok"] for a in attempts)
    rows = [r for a in attempts for r in a["runs"]]
    group["missing_runs"] = sum(max(0, a.get("expected_runs", len(a["runs"])) - len(a["runs"])) for a in attempts)
    group["aborted_runs"] = sum(r.get("outcome") not in ("ok", "failed") for r in rows)
    group["failed_runs"] = sum(r.get("outcome") == "failed" for r in rows)
    expected = 5 if mode in ("cold", "startup") else 1
    group["pending_attempts"] = max(0, expected - len(attempts))
    if (group["failed_attempts"] or group["failed_runs"] or group["missing_runs"] or
            group["aborted_runs"] or len(attempts) != expected):
        return
    group["capture_ok"] = True
    if mode == "warm" and rows:
        group["warmup_ms"] = rows[0]["raster_ms"]
        rows = rows[1:]
    if mode in ("cold", "warm", "miss") and len(rows) == 5:
        times = [r["raster_ms"] for r in rows]
        if sample == "protected.pdf":
            group.update(submit_to_pixels_ms=times, median_submit_to_pixels_ms=statistics.median(times),
                         max_submit_to_pixels_ms=max(times))
        else:
            group.update(reopen_ms=times, median_ms=statistics.median(times), max_ms=max(times))
            if target:
                group["timing_gate"] = ("diagnostic_only" if group.get("diagnostic_only", True) else
                                        "met" if group["median_ms"] <= target else "exceeded")
                group["delta_ms"] = group["median_ms"] - target
    if mode == "gesture":
        phases = attempts[0]["gesture_phases"]
        group["gesture_phases"] = phases
        frames = sum(p["window_frames"] for p in phases.values())
        over = sum(p["over_refresh_budget"] for p in phases.values())
        group["gesture_total"] = {
            "window_frames": frames, "over_refresh_budget": over, "over_percent": 100 * over / frames,
            "observed_fps": frames / sum(p["seconds"] for p in phases.values()),
            "missed_reports": sum(p["missed_reports"] for p in phases.values()),
            "sampled_peak_pss_kb": max(p["sampled_peak_pss_kb"] for p in phases.values()),
        }
        scroll = phases["fast_scroll"]
        group["fast_scroll_observation"] = ("incomplete_frames" if scroll["missed_reports"] else
                                            "within_target" if scroll["over_percent"] <= 2 else "above_target")
    if mode == "stability" and len(rows) == 30:
        # Compare two windows rather than single extrema. This is not a leak verdict.
        group["last5_minus_first5_median"] = {
            name: statistics.median(r[name] for r in rows[-5:]) - statistics.median(r[name] for r in rows[:5])
            for name in ("settled_pss_kb", "heap_bytes", "native_bytes", "fds", "threads")
        }
    if rows:
        for key in ("return_ms", "toolbar_ms", "first_hit_ms", "hd_us", "unlock_us", "unlocked_to_pixels_us",
                    "process_to_shelf_ms", "cancel_us"):
            if all(key in r for r in rows):
                group["median_" + key] = statistics.median(r[key] for r in rows)
