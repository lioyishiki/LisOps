#!/usr/bin/env python3
"""Prove that the actual web type-check command rejects a TypeScript error."""

import argparse
import json
import os
import shutil
import subprocess
import time
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def typescript_negative() -> dict:
    fixture = ROOT / "lisops-web/src" / f"ci-negative-{uuid.uuid4().hex}.ts"
    npm = shutil.which("npm.cmd" if os.name == "nt" else "npm")
    if npm is None:
        raise SystemExit("npm is required; negative case cannot be skipped")
    started = time.monotonic()
    try:
        fixture.write_text('export const syntheticTypeError: number = "synthetic-type-error";\n', encoding="utf-8")
        completed = subprocess.run([npm, "run", "typecheck"], cwd=ROOT / "lisops-web", capture_output=True, text=True, timeout=120)
    finally:
        fixture.unlink(missing_ok=True)
    diagnosed = "TS2322" in completed.stdout + completed.stderr
    return {
        "case": "typescript-type-error", "expected": "nonzero exit with TS2322",
        "exitCode": completed.returncode, "diagnosticCode": "TS2322" if diagnosed else "NOT_FOUND",
        "status": "PASS" if completed.returncode != 0 and diagnosed else "FAIL",
        "fixtureRemoved": not fixture.exists(), "durationSeconds": round(time.monotonic() - started, 3),
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report", type=Path, required=True)
    arguments = parser.parse_args()
    report = typescript_negative()
    arguments.report.parent.mkdir(parents=True, exist_ok=True)
    arguments.report.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report))
    if report["status"] != "PASS":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
