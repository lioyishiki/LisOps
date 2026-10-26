#!/usr/bin/env python3
"""类型检查负例入口：确认前端实际检查命令能拒绝 TypeScript 类型错误。"""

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
    """创建唯一命名的错误夹具，运行真实类型检查并保证最后删除夹具。

    Returns:
        类型错误用例的实际退出码、TS2322 检出状态、夹具清理状态和耗时。

    Raises:
        SystemExit: 未找到 npm，无法执行必须运行的类型错误负例。
        subprocess.TimeoutExpired: 类型检查超过一百二十秒；临时夹具仍会清理。
    """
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
    """运行类型检查负例，保存证据并在未检出预期错误时失败退出。

    Raises:
        SystemExit: 实际类型检查未同时产生非零退出码和 TS2322 诊断。
    """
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
