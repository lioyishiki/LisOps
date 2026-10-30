#!/usr/bin/env python3
"""公开配置扫描入口：拒绝本机路径、私网地址和写死的依赖服务配置。"""

import argparse
import ipaddress
import json
import re
import subprocess
import sys
import uuid
from urllib.parse import urlsplit
from pathlib import Path

from public_scan import ROOT, scan_report, selected_documents, write_report

DRIVE_PATH = re.compile(r"(?<![A-Za-z])[A-Za-z]:(?:\\|/(?!/))")
HOME_PATH = re.compile(r"(?:/Users/|/home/)[A-Za-z0-9_.-]+/")
IPV4 = re.compile(r"(?<![0-9.])(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?![0-9.])")
PRIVATE_NETWORKS = tuple(ipaddress.ip_network(network) for network in ((0x0A000000, 8), (0xAC100000, 12), (0xC0A80000, 16)))
DEPENDENCY_ENDPOINT = re.compile(r'''(?im)^\s*["']?[\w.\-]*(?:url|uri|target|endpoint|address|server-addr|host)[\w.\-]*["']?\s*[:=]\s*["']?(?:jdbc:[^\s]+|(?:https?|redis|amqp|grpc)://[^\s]+|(?:localhost|127\.0\.0\.1)(?::[0-9]+)?)''')
CONFIG_EXTENSIONS = {".yaml", ".yml", ".json", ".toml", ".properties", ".ini", ".env", ".example"}
ARTIFACT_LOCKS = {"lisops-ai-service/dependencies.lock.json", "lisops-web/package-lock.json",
                  "lisops-server/.mvn/wrapper/maven-wrapper.properties"}
ARTIFACT_HOSTS = {"pypi.org": "/pypi/", "files.pythonhosted.org": "/packages/",
                  "registry.npmjs.org": "/", "repo.maven.apache.org": "/maven2/"}


def official_artifact_reference(relative_path: str, assignment: str) -> bool:
    """仅允许锁定清单中的官方依赖下载或受限赞助链接，拒绝夹带认证信息。

    Args:
        relative_path: 当前被扫描文件相对于扫描根目录的路径，仅用于规则判断和报告定位。
        assignment: 待判断的完整依赖地址赋值文本。

    Returns:
        文件在锁定白名单且地址属于允许的官方制品或受限赞助链接时为 True。
    """
    if relative_path not in ARTIFACT_LOCKS:
        return False
    match = re.search(r'https://[^\s\"\'<>]+', assignment)
    if match is None:
        return False
    reference = urlsplit(match[0].rstrip(","))
    if relative_path == "lisops-web/package-lock.json" and reference.geturl() == "https://eslint.org/donate":
        return True
    if relative_path == "lisops-web/package-lock.json" and reference.netloc in {"github.com", "opencollective.com", "tidelift.com"}:
        return (not reference.username and not reference.password and not reference.fragment
                and reference.query in ("", "sponsor=1"))
    prefix = ARTIFACT_HOSTS.get(reference.netloc)
    return (prefix is not None and reference.path.startswith(prefix) and not reference.username
            and not reference.password and not reference.query and not reference.fragment)


def private_addresses(content: str) -> bool:
    """解析文本中的 IPv4 地址，判断是否落入私有网络范围。

    Args:
        content: 待扫描的公开文件文本。

    Returns:
        文本包含任意 RFC 1918 私有 IPv4 地址时为 True。
    """
    for candidate in IPV4.findall(content):
        try:
            address = ipaddress.ip_address(candidate)
        except ValueError:
            continue
        if any(address in network for network in PRIVATE_NETWORKS):
            return True
    return False


def inspect_configuration(relative_path: str, content: str) -> list[str]:
    """按公开文件类型检查环境泄漏风险，仅返回原因代码。

    Args:
        relative_path: 当前被扫描文件相对于扫描根目录的路径，仅用于规则判断和报告定位。
        content: 待扫描文件的 UTF-8 文本。

    Returns:
        本机路径、私网地址和写死依赖端点等规则命中的原因码列表。
    """
    reasons = []
    local_deployment = relative_path.startswith("deploy/local/")
    if DRIVE_PATH.search(content):
        reasons.append("WORKSTATION_DRIVE_PATH")
    if not local_deployment and HOME_PATH.search(content):
        reasons.append("WORKSTATION_HOME_PATH")
    if private_addresses(content):
        reasons.append("PRIVATE_NETWORK_ADDRESS")
    if Path(relative_path).suffix in CONFIG_EXTENSIONS and not local_deployment:
        if any("${" not in endpoint[0] and "<" not in endpoint[0]
               and not official_artifact_reference(relative_path, endpoint[0])
               for endpoint in DEPENDENCY_ENDPOINT.finditer(content)):
            reasons.append("HARDCODED_DEPENDENCY_ENDPOINT")
    return reasons


def negative_self_test() -> dict:
    """构造临时违规配置，确认实际扫描入口拒绝它并清理夹具。

    Returns:
        真实子进程退出码、命中规则和临时文件清理状态。

    Raises:
        subprocess.TimeoutExpired: 配置扫描子进程在三十秒内没有完成。
    """
    fixture = ROOT / ".build/security-negative" / f"config-{uuid.uuid4().hex}.yaml"
    report_path = fixture.with_suffix(".report.json")
    fixture.parent.mkdir(parents=True, exist_ok=True)
    workstation_path = "Z" + ":/SyntheticUser/work"
    private_address = ".".join(("192", "168", "230", "231"))
    fixture_text = f'workspace: "{workstation_path}"\nremoteAddress: http://{private_address}:8080\n'
    try:
        fixture.write_text(fixture_text, encoding="utf-8")
        completed = subprocess.run([sys.executable, __file__, "--file", str(fixture), "--report", str(report_path)], capture_output=True, timeout=30)
        rejected = json.loads(report_path.read_text(encoding="utf-8"))
        detected = [finding["reason"] for finding in rejected["findings"]]
    finally:
        fixture.unlink(missing_ok=True)
        report_path.unlink(missing_ok=True)
    expected = {"WORKSTATION_DRIVE_PATH", "PRIVATE_NETWORK_ADDRESS", "HARDCODED_DEPENDENCY_ENDPOINT"}
    passed = completed.returncode == 1 and expected <= set(detected)
    return {"status": "PASS" if passed else "FAIL", "rejectedExitCode": completed.returncode, "detectedReasons": detected, "fixtureRemoved": not fixture.exists() and not report_path.exists()}


def main() -> None:
    """选择待扫描文本，执行配置检查并将脱敏报告写入指定位置。

    Raises:
        SystemExit: 扫描结果或负例自检没有通过，以退出码一结束。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--directory", type=Path)
    source.add_argument("--file", type=Path)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--negative-self-test", action="store_true")
    arguments = parser.parse_args()
    report = scan_report(selected_documents(arguments), inspect_configuration)
    if arguments.negative_self_test:
        report["negativeSelfTest"] = negative_self_test()
        if report["negativeSelfTest"]["status"] != "PASS":
            report["status"] = "FAIL"
    write_report(report, arguments.report)
    if report["status"] != "PASS":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
