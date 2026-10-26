#!/usr/bin/env python3
"""敏感信息扫描入口：检查 Git 暂存文本或指定目录中的高置信度凭据。"""

import argparse
import base64
import json
import re
import subprocess
import sys
import uuid
from pathlib import Path

from public_scan import ROOT, scan_report, selected_documents, write_report

TOKEN_PATTERNS = {
    "GITHUB_TOKEN": re.compile(r"\b(?:gh[pousr]_[A-Za-z0-9]{30,255}|github_pat_[A-Za-z0-9_]{40,255})\b"),
    "PRIVATE_KEY": re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
    "JWT_TOKEN": re.compile(r"\beyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{12,}\b"),
    "AWS_ACCESS_KEY": re.compile(r"\bAKIA[A-Z0-9]{16}\b"),
}
ASSIGNMENT = re.compile(r'''(?im)^\s*["']?(?:[A-Z0-9_.-]*[_-])?(?:password|passwd|pass|secret|token|api[_-]?key|access[_-]?key|client[_-]?secret)["']?\s*[:=]\s*["']([^"'\r\n]{20,})["']''')


# 识别允许公开的环境变量引用和凭据占位符。
def is_placeholder(assigned: str) -> bool:
    return assigned.startswith(("${", "<", "CHANGE_ME", "REPLACE_ME", "YOUR_")) or assigned in {"NOT_IMPLEMENTED", "NOT_CONFIGURED"}


# 匹配令牌、私钥和明文凭据赋值，只返回命中的规则名称。
def inspect_secrets(relative_path: str, content: str) -> list[str]:
    reasons = [reason for reason, pattern in TOKEN_PATTERNS.items() if pattern.search(content)]
    if any(not is_placeholder(match[1]) for match in ASSIGNMENT.finditer(content)):
        reasons.append("HARDCODED_CREDENTIAL_ASSIGNMENT")
    return reasons


# 使用合成凭据验证扫描入口确实拒绝违规文本，并清理临时文件。
def negative_self_test() -> dict:
    fixture = ROOT / ".build/security-negative" / f"secret-{uuid.uuid4().hex}.txt"
    report_path = fixture.with_suffix(".report.json")
    fixture.parent.mkdir(parents=True, exist_ok=True)
    synthetic_token = "gh" + "p_" + "SYNTHETICONLY" * 4
    synthetic_header = base64.urlsafe_b64encode(b'{"alg":"none"}').decode().rstrip("=")
    fixture_text = f'password = "SYNTHETIC_ONLY_PASSWORD"\n{synthetic_token}\n{synthetic_header}.SYNTHETIC_PAYLOAD.SYNTHETIC_SIGNATURE\n'
    try:
        fixture.write_text(fixture_text, encoding="utf-8")
        completed = subprocess.run([sys.executable, __file__, "--file", str(fixture), "--report", str(report_path)], capture_output=True, timeout=30)
        rejected = json.loads(report_path.read_text(encoding="utf-8"))
        detected = [finding["reason"] for finding in rejected["findings"]]
    finally:
        fixture.unlink(missing_ok=True)
        report_path.unlink(missing_ok=True)
    expected = {"GITHUB_TOKEN", "JWT_TOKEN", "HARDCODED_CREDENTIAL_ASSIGNMENT"}
    passed = completed.returncode == 1 and expected <= set(detected)
    return {"status": "PASS" if passed else "FAIL", "rejectedExitCode": completed.returncode, "detectedReasons": detected, "fixtureRemoved": not fixture.exists() and not report_path.exists()}


# 解析扫描来源，执行敏感信息检查并按报告结果设置退出状态。
def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--directory", type=Path)
    source.add_argument("--file", type=Path)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--negative-self-test", action="store_true")
    arguments = parser.parse_args()
    report = scan_report(selected_documents(arguments), inspect_secrets)
    if arguments.negative_self_test:
        report["negativeSelfTest"] = negative_self_test()
        if report["negativeSelfTest"]["status"] != "PASS":
            report["status"] = "FAIL"
    write_report(report, arguments.report)
    if report["status"] != "PASS":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
