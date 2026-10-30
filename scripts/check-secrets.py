#!/usr/bin/env python3
"""使用锁定的 Gitleaks 扫描 Git 暂存文本，输出不含秘密的公开报告。"""

import argparse
import json
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path, PurePosixPath

from public_scan import ROOT, selected_documents, write_report


def gitleaks_report(documents) -> dict:
    """将选定版本交给标准引擎，仅投影路径和规则名。

    Args:
        documents: 相对路径与可解码文本的二元组迭代器。

    Returns:
        含扫描数量、状态及脱敏命中定位的报告。

    Raises:
        RuntimeError: 工具不可用、扫描路径非法或引擎执行失败。
        subprocess.TimeoutExpired: 标准扫描器在限定时间内未完成。
    """
    go = shutil.which("go")
    if go is None:
        raise RuntimeError("Locked Go toolchain required for Gitleaks")
    workspace = ROOT / ".build"
    workspace.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="lisops-secret-scan-", dir=workspace) as temporary:
        scratch = Path(temporary)
        source = scratch / "source"
        source.mkdir()
        count = snapshot_documents(documents, source)
        ignore = scratch / ".gitleaksignore"
        ignore.touch()
        report_file = scratch / "redacted.json"
        command = [go, "-C", str(ROOT / "lisops-tools"), "tool", "gitleaks", "dir", str(source),
                   "--config", str(ROOT / ".gitleaks.toml"), "--no-banner", "--redact=100",
                   "--ignore-gitleaks-allow", "--gitleaks-ignore-path", str(ignore),
                   "--report-format=json", "--report-path", str(report_file), "--timeout=60"]
        completed = subprocess.run(command, cwd=ROOT, capture_output=True, timeout=180)
        if completed.returncode not in (0, 1) or not report_file.is_file():
            raise RuntimeError("GITLEAKS_EXECUTION_FAILED")
        raw_findings = json.loads(report_file.read_text(encoding="utf-8")) or []
        findings = sorted({(relative_finding(finding["File"], source), finding["RuleID"])
                           for finding in raw_findings})
        return {"status": "FAIL" if findings else "PASS", "engine": "gitleaks@8.30.1",
                "filesScanned": count, "findings": [{"path": path, "reason": rule} for path, rule in findings]}


def snapshot_documents(documents, source: Path) -> int:
    """保存待扫描版本，禁止选定路径逃离本次临时目录。

    Args:
        documents: 相对路径与文本的二元组迭代器。
        source: 本次扫描专用空目录。

    Returns:
        实际写入的文本文件数量。

    Raises:
        RuntimeError: 输入路径包含绝对路径、驱动器或上级目录。
    """
    count = 0
    for relative, content in documents:
        if content is None:
            continue
        path = PurePosixPath(relative)
        if path.is_absolute() or ".." in path.parts or ":" in relative or "\\" in relative:
            raise RuntimeError("SECRET_SCAN_PATH_INVALID")
        destination = source.joinpath(*path.parts)
        destination.parent.mkdir(parents=True, exist_ok=True)
        destination.write_text(content, encoding="utf-8")
        count += 1
    return count


def relative_finding(filename: str, source: Path) -> str:
    """将引擎定位转换为所选文件的相对路径，拒绝不属于扫描源的报告。

    Args:
        filename: 标准引擎返回的文件位置。
        source: 本次临时扫描源目录。

    Returns:
        不含本机目录的 POSIX 相对路径。
    """
    candidate = Path(filename)
    return candidate.resolve().relative_to(source.resolve()).as_posix()


def negative_self_test() -> dict:
    """用没有实际权限的合成令牌证明标准引擎真实拒绝秘密。

    Returns:
        真实扫描退出等价状态和规则名，不包含合成内容。
    """
    synthetic_token = "gh" + "p_" + "SYNTHETICONLY" * 4
    fixture = 'password = "SYNTHETIC_ONLY_PASSWORD"\n' + synthetic_token + "\n"
    rejected = gitleaks_report([("synthetic-negative.txt", fixture)])
    reasons = [finding["reason"] for finding in rejected["findings"]]
    passed = "github-pat" in reasons and "lisops-credential-assignment" in reasons
    return {"status": "PASS" if passed else "FAIL", "rejectedExitCode": 1 if rejected["status"] == "FAIL" else 0,
            "detectedReasons": reasons, "fixtureRemoved": True}


def main() -> None:
    """保留公开扫描参数，工具失败与秘密命中均不得报告通过。"""
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--directory", type=Path)
    source.add_argument("--file", type=Path)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--negative-self-test", action="store_true")
    arguments = parser.parse_args()
    try:
        report = gitleaks_report(selected_documents(arguments))
        if arguments.negative_self_test:
            report["negativeSelfTest"] = negative_self_test()
            if report["negativeSelfTest"]["status"] != "PASS":
                report["status"] = "FAIL"
    except (RuntimeError, ValueError, OSError, subprocess.SubprocessError):
        report = {"status": "FAIL", "reason": "SECRET_SCANNER_UNAVAILABLE"}
    write_report(report, arguments.report)
    if report["status"] != "PASS":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
