"""在显式隔离 PG/VM 上运行真实接收生命周期短测，不执行长期容量或全部故障时长。"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
from pathlib import Path

from fixture_support import FixtureError, fixture_endpoint, isolated_config


def run_checks(arguments: argparse.Namespace) -> int:
    """向测试进程注入外部凭据，正式 Flyway 在随机 schema 内运行。

    Args:
        arguments: Maven、settings、缓存和外部隔离配置。
    Returns:
        真实 Maven 运行退出码。
    Raises:
        FixtureError: 缺隔离声明或目标不是回环地址。
        OSError: Maven 或输出文件无法使用。
    """
    configuration = isolated_config(arguments.config)
    database = configuration["postgres"]
    if not database["jdbcUrl"].startswith("jdbc:postgresql://"):
        raise FixtureError("FIXTURE_JDBC_REQUIRED")
    fixture_endpoint(database["container"], database["jdbcUrl"].replace("jdbc:postgresql:", "http:", 1), 5432)
    fixture_endpoint(configuration["victoriametrics"]["container"], configuration["victoriametrics"]["endpoint"], 8428)
    environment = {**os.environ, "LISOPS_METRICS_TEST_JDBC_URL": database["jdbcUrl"],
        "LISOPS_METRICS_TEST_USER": database["user"], "LISOPS_METRICS_TEST_PASSWORD": database["password"],
        "LISOPS_METRICS_TEST_VM_ENDPOINT": configuration["victoriametrics"]["endpoint"]}
    command = [str(arguments.maven), "-B", "-ntp", "-s", str(arguments.settings), "-f", "lisops-server/pom.xml",
        "-pl", "lisops-control-plane", "-am", "-Dit.test=MetricLedgerIntegrationTest",
        "-Dfailsafe.failIfNoSpecifiedTests=false", "-P", "integration", "test-compile", "failsafe:integration-test", "failsafe:verify"]
    if arguments.local_repository:
        command.insert(1, "-Dmaven.repo.local=" + str(arguments.local_repository.resolve()))
    arguments.output.parent.mkdir(parents=True, exist_ok=True)
    with arguments.output.open("w", encoding="utf-8") as log:
        completed = subprocess.run(command, cwd=Path(__file__).resolve().parents[2], env=environment,
                                   stdout=log, stderr=subprocess.STDOUT, check=False)
    return completed.returncode


def main() -> int:
    """缺配置输出未运行；真实失败保留非零退出而不输出私有配置内容。

    Returns:
        成功为零、未配置为二、失败为一。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path)
    repository = Path(__file__).resolve().parents[2]
    parser.add_argument("--maven", type=Path,
                        default=repository / "lisops-server" / ("mvnw.cmd" if os.name == "nt" else "mvnw"))
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--local-repository", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    if not arguments.config or not arguments.settings:
        print(json.dumps({"status": "PLANNED", "reason": "ISOLATED_CONFIG_AND_SETTINGS_REQUIRED"}))
        return 2
    try:
        status = run_checks(arguments)
    except (FixtureError, OSError, KeyError) as failure:
        print(json.dumps({"status": "FAILED", "reason": str(failure) if isinstance(failure, FixtureError) else "LEDGER_CHECK_UNAVAILABLE"}))
        return 1
    print(json.dumps({"status": "DEVELOPMENT_CHECK_COMPLETED" if status == 0 else "FAILED",
                      "longFaultWindowsStatus": "PLANNED", "steadyStateStatus": "PLANNED"}))
    return 0 if status == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
