"""Host-side adversarial cases for adb/am output. No emulator required."""
import unittest

from device_gate import installed, parse, plan


def event(code, name="one", count=1):
    return (f"INSTRUMENTATION_STATUS: class=a.Example\n"
            f"INSTRUMENTATION_STATUS: test={name}\n"
            f"INSTRUMENTATION_STATUS: numtests={count}\n"
            f"INSTRUMENTATION_STATUS_CODE: {code}\n")


FINISH = "INSTRUMENTATION_RESULT: stream=\nOK (1 test)\nINSTRUMENTATION_CODE: -1\n"
GOOD = event(1) + event(0) + FINISH
EXPECTED = {"a.Example#one"}


class GateTest(unittest.TestCase):
    def test_group_requires_every_named_case(self):
        cases = sorted(plan("app"))[:3]
        self.assertEqual(plan("app", ",".join(cases)), set(cases))
        for invalid in ("", "missing#method"):
            with self.assertRaises(ValueError):
                plan("app", cases[0] + "," + invalid)

    def test_install(self):
        self.assertTrue(installed("Performing Streamed Install\nSuccess\n", 0))
        self.assertFalse(installed("Failure [INSTALL_FAILED_ALREADY_EXISTS]", 0))
        self.assertFalse(installed("Success\nFailure [INSTALL_FAILED]", 0))
        self.assertFalse(installed("Success", 1))

    def test_completed(self):
        self.assertTrue(parse(GOOD, EXPECTED)["ok"])

    def test_statuses_even_if_ok(self):
        for code, label in [(-4, "assumption"), (-3, "ignored"), (-2, "failed"), (-1, "error")]:
            with self.subTest(code=code):
                result = parse(event(1) + event(code) + FINISH, EXPECTED)
                self.assertFalse(result["ok"])
                self.assertEqual(result["counts"][label], 1)
                self.assertEqual(result["passed_tests"], 0)

    def test_missing_wrong_extra_or_duplicate_events(self):
        for bad in [FINISH, event(1) + FINISH, event(0) + FINISH,
                    event(1, "other") + event(0) + FINISH, GOOD.replace("one", "two"),
                    event(1) + GOOD, event(1) + event(0) + GOOD, GOOD.replace("numtests=1", "numtests=2")]:
            with self.subTest(log=bad):
                self.assertFalse(parse(bad, EXPECTED)["ok"])

    def test_truncated_crashed_or_zero(self):
        self.assertFalse(parse(FINISH.replace("1 test", "0 tests"), set())["ok"])
        self.assertFalse(parse(GOOD, EXPECTED, 1)["ok"])
        for bad in [GOOD.split("INSTRUMENTATION_CODE")[0], GOOD.replace("-1", "0"),
                    GOOD + "TIMEOUT", GOOD.replace("OK (1 test)", "OK (0 tests)"),
                    "INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n" + GOOD]:
            self.assertFalse(parse(bad, EXPECTED)["ok"])

    def test_expected_manifest(self):
        for module in ["app", "engine", "storage"]:
            self.assertTrue(plan(module))
        self.assertIn("cn.yuegou.app.PdfAcceptanceTest#selectFixtureInSystemPicker", plan("app"))
        self.assertNotIn("cn.yuegou.app.StageReimportUi#verifyIndependentCopy", plan("app"))
        self.assertEqual(len(plan("app", "cn.yuegou.app.StageReimportUi")), 1)
        self.assertEqual(len(plan("app", "cn.yuegou.app.StageRegistrationUi")), 1)
        self.assertIn("cn.yuegou.storage.LibraryTest#unsupportedLibrariesAreNeverClearedOrSilentlyOpened", plan("storage"))
        self.assertIn("cn.yuegou.storage.LibraryTest#snapshotRefreshKeepsOldVersionOnFailureAndNeverGuessesDuplicateQuote", plan("storage"))
        with self.assertRaises(ValueError):
            plan("app", "cn.yuegou.app.Typo")
