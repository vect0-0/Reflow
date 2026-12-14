"""Fail closed on stale/empty CI folders. Run in a clean checkout after lint and unit tests."""
from pathlib import Path
from xml.etree import ElementTree


def check(build):
    lint = ElementTree.parse(build / "reports/lint-results-debug.xml").getroot()
    if lint.tag != "issues" or any(issue.get("severity") in {"Error", "Fatal"} for issue in lint):
        raise ValueError(f"{build}: lint failed")
    total = 0
    for report in (build / "test-results/testDebugUnitTest").glob("TEST-*.xml"):
        suite = ElementTree.parse(report).getroot()
        cases = suite.findall("testcase")
        if (suite.tag != "testsuite" or not cases or len(cases) != int(suite.attrib["tests"])
                or any(int(suite.attrib[k]) for k in ("errors", "failures", "skipped"))
                or any(case.find(k) is not None for case in cases for k in ("error", "failure", "skipped"))):
            raise ValueError(f"Invalid or failed test suite: {report}")
        total += len(cases)
    if not total:
        raise ValueError(f"{build}: missing test reports")
    return total


if __name__ == "__main__":
    for module in ("app", "engine", "storage"):
        print(module, check(Path(module) / "build"), "passed")
