import unittest
from perf_capture import event

from perf_report import parse_gestures, parse_runs, probe_log, summarize


class PerformanceReports(unittest.TestCase):
    record = ("run=0 open_id=1 click_us=5 db_us=12 validate_us=45 index_us=12 reader_us=50 parse_us=12 "
              "pixel_confirm_lag_us=30 pixel_copy_count=1 prompt_and_input_ms=0 "
              "layout_us=60 raster_ms=4 readable_us=4199 probe_scan_us=1 probe_verify_us=1 pixel_copy_us=1 "
              "index_hit_count=1 return_ms=60 outcome=ok settled_pss_kb=40 sampled_peak_pss_kb=400 "
              "pss_count=2 pss_ms_kb=0:400,200:100 heap_bytes=1 native_bytes=2 threads=3 fds=4 "
              "gc_count=0 gc_time=0 bytes_allocated=600")

    def test_missing_or_wrong_cache_never_passes(self):
        self.assertEqual([], parse_runs(self.record, "record.txt", "cold", 1)[1])
        for key in ("pixel_copy_us", "pss_ms_kb", "index_hit_count", "parse_us", "gc_time"):
            self.assertTrue(parse_runs(self.record.replace(key, "missing"), "record.txt", "cold", 1)[1])
        self.assertTrue(parse_runs(self.record, "record.txt", "miss", 1)[1])
        self.assertTrue(parse_runs(self.record, "paper.pdf", "cold", 1)[1])
        self.assertTrue(parse_runs(self.record, "protected.pdf", "cold", 1)[1])
        self.assertTrue(parse_runs(self.record, "record.txt", "cold", 1, strict=True)[1])

    def test_missing_pixels_and_malformed_fields_fail_closed(self):
        for key in ("pixel_confirm_lag_us", "pixel_copy_count", "prompt_and_input_ms", "open_id"):
            self.assertTrue(parse_runs(self.record.replace(key, "missing"), "record.txt", "cold", 1)[1])
        for bad in ("pixel_copy_count=0", "index_hit_count=unknown", "run=unknown", "pss_ms_kb=0:1,2:1,"):
            key = bad.split("=")[0]
            changed = " ".join(bad if entry.startswith(key + "=") else entry for entry in self.record.split())
            self.assertTrue(parse_runs(changed, "record.txt", "cold", 1)[1])
        self.assertTrue(parse_runs(self.record + " raster_ms=1", "record.txt", "cold", 1)[1])

    def test_crash_with_partial_output_is_not_zero_failures(self):
        group = dict(mode="warm", sample="record.txt",
                     attempts=[dict(ok=False, expected_runs=6, runs=[dict(outcome="ok"), dict(run=1)])])
        summarize(group)
        self.assertEqual(group["missing_runs"], 4)
        self.assertEqual(group["aborted_runs"], 1)
        self.assertEqual(group["timing_gate"], "unverified")
        self.assertFalse(group["capture_ok"])

    def test_timing_gate_is_separate_from_capture(self):
        for ms, diagnostic, expected in [(200, False, "met"), (201, False, "exceeded"),
                                         (199, True, "diagnostic_only")]:
            group = dict(mode="warm", sample="record.txt", diagnostic_only=diagnostic,
                         attempts=[dict(ok=True, runs=[dict(raster_ms=ms, outcome="ok")] * 6)])
            summarize(group)
            self.assertTrue(group["capture_ok"])
            self.assertEqual(group["timing_gate"], expected)

    def test_gestures_require_three_complete_phases(self):
        text = "\n".join(f"phase={phase} seconds=30 window_frames=1800 observed_fps=60 over_refresh_budget=18 "
                         "over_percent=1 missed_reports=0 p95_ms=8 max_ms=20 pss_count=150 sampled_peak_pss_kb=50"
                         for phase in ("pinch", "edges", "fast_scroll"))
        phases, errors = parse_gestures(text)
        self.assertFalse(errors)
        group = dict(mode="gesture", attempts=[dict(ok=True, runs=[dict(outcome="ok")], gesture_phases=phases)])
        summarize(group)
        self.assertEqual(group["gesture_total"]["window_frames"], 5400)
        self.assertEqual(group["gesture_total"]["over_percent"], 1)
        self.assertEqual(group["fast_scroll_observation"], "within_target")
        for incomplete in (text.split("\n", 1)[1], text + "\n" + text, text.replace("seconds=30", "seconds=29"),
                           text.replace("over_percent=1", "over_percent=nan"), text.replace("max_ms=20", "max_ms=1"),
                           text.replace("pss_count=150", "pss_count=0")):
            self.assertTrue(parse_gestures(incomplete)[1])

    def test_failure_is_not_a_fast_run(self):
        group = dict(mode="warm", attempts=[dict(ok=False, runs=[dict(outcome="failed")])])
        summarize(group)
        self.assertNotIn("median_ms", group)
        self.assertEqual(group["failed_runs"], 1)

    def test_repaired_index_does_not_count_as_warm_hit(self):
        second = self.record.replace("run=0", "run=1").replace("open_id=1", "open_id=2")
        pair = self.record + "\n" + second
        self.assertEqual([], parse_runs(pair, "record.txt", "warm", 2)[1])
        self.assertTrue(parse_runs(pair + " index_miss_count=1", "record.txt", "warm", 2)[1])

    def test_unlock_and_display_have_distinct_clocks(self):
        log = self.record + " unlock_us=500 unlock_done_us=3000"
        runs, missing = parse_runs(log,"protected.pdf","cold",1)
        self.assertEqual([],missing)
        self.assertEqual(runs[0]["unlocked_to_pixels_us"],1199)
        self.assertTrue(parse_runs(log.replace("3000", "6000"),"protected.pdf","cold",1)[1])
        group = dict(mode="cold", sample="protected.pdf", attempts=[dict(ok=True, runs=runs)] * 5)
        summarize(group)
        self.assertNotIn("median_ms", group)
        self.assertEqual(group["median_submit_to_pixels_ms"], 4)
        self.assertEqual(group["median_unlocked_to_pixels_us"], 1199)
        self.assertEqual(group["timing_gate"], "not_applicable")

    def test_warm_excludes_only_warmup(self):
        rows = [dict(raster_ms=n, outcome="ok") for n in [999, 16, 24, 1, 2, 20]]
        group = dict(mode="warm", attempts=[dict(ok=True, runs=rows)])
        summarize(group)
        self.assertEqual((group["median_ms"], group["max_ms"]), (16, 24))

    def test_no_stack_or_system_messages(self):
        log = probe_log("INSTRUMENTATION_STATUS: a00=run=0\njava.lang.IllegalStateException: PRIVATE\n"
                        "INSTRUMENTATION_STATUS: stream=PRIVATE\nOK (1 test)")
        self.assertNotIn("PRIVATE", log)
        self.assertIn("run=0", log)
        self.assertIn("OK (1 test)", log)

    def test_exit_attribution_is_pid_scoped_and_redacted(self):
        pids = set()
        self.assertIsNone(event("am_proc_start: [0,20,3,unrelated,activity]", pids))
        self.assertEqual("pid=23 event=start", event("am_proc_start: [0,23,3,cn.yuegou.app,activity]", pids))
        self.assertIsNone(event("21 1 F libc: Fatal signal 11 PRIVATE", pids))
        self.assertEqual("pid=23 event=native signal=11", event("23 1 F libc: Fatal signal 11 PRIVATE", pids))
        self.assertEqual("pid=23 event=java exception=java.lang.Error",
                         event("am_crash: [0,23,cn.yuegou.app,1,java.lang.Error,PRIVATE]", pids))
        self.assertEqual("pid=23 event=kill reason=instrumentation_stop",
                         event("am_kill: [0,23,cn.yuegou.app,0,instrumentation PRIVATE]", pids))
        self.assertNotIn("PRIVATE", probe_log("Error: INSTRUMENTATION_STATUS: a00=PRIVATE"))
        event("am_proc_died: [0,23,cn.yuegou.app]", pids)
        self.assertIsNone(event("23 1 F libc: Fatal signal 11 PRIVATE", pids))

    def test_restore_cannot_complete_gesture(self):
        record = self.record + (" preview_hit_count=1 hd_id=1 hd_draw_us=2 hd_us=3 hd_page=1 hd_viewport=8"
            " hd_status=committed hd_initial_missing=2 hd_missing=0 hd_up_ns=1000 hd_stable_ns=2000"
            " hd_draw_ns=3000 hd_commit_ns=4000 hd_seal_ns=5000 hd_restore_ns=6000")
        self.assertFalse(parse_runs(record, "paper.pdf", "gesture", 1)[1])
        for bad in ("hd_restore_ns=1900", "hd_missing=1", "hd_status=timeout", "hd_us=2"):
            key = bad.partition("=")[0] + "="
            changed = " ".join(bad if pair.startswith(key) else pair for pair in record.split())
            self.assertTrue(parse_runs(changed, "paper.pdf", "gesture", 1)[1])


if __name__ == "__main__":
    unittest.main()
