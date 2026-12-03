#!/usr/bin/env python3
"""Print :app:test totals; fail if either flavor has missing or failing XML results."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[3] / "app/build/test-results"
ok = True
for flavor in ("Omdroid", "Tensorfold"):
    total = failed = skipped = 0
    for path in (root / f"test{flavor}DebugUnitTest").glob("TEST-*.xml"):
        report = ET.parse(path).getroot()
        total += int(report.get("tests", "0"))
        failed += int(report.get("failures", "0")) + int(report.get("errors", "0"))
        skipped += int(report.get("skipped", "0"))
    print(flavor, "unit tests", total, "failed", failed, "skipped", skipped)
    ok = ok and total > 0 and failed == 0
sys.exit(0 if ok else 1)
