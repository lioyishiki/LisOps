#!/usr/bin/env python3
"""基础设施协议检查入口：在隔离项目中执行实际服务协议检查并生成脱敏报告。"""

from __future__ import annotations

import argparse
import datetime as dt
import json
import logging
import os
import re
import sys
import time
from pathlib import Path

from common import CheckFailure, Context, DEFAULT_PORTS, load_env
from nacos_metrics_storage import minio, nacos, victoriametrics
from postgres_redis import postgres, redis
from rabbitmq import rabbitmq


CHECKS = {"postgres": postgres, "redis": redis, "rabbitmq": rabbitmq,
          "nacos": nacos, "victoriametrics": victoriametrics, "minio": minio}


def write_json(path: Path, document: dict) -> None:
    """先写同目录临时文件再替换目标，减少报告或夹具状态半写入的风险。

    Args:
        path: 需要更新的报告或夹具状态文件路径。
        document: 准备序列化为 JSON 的报告或状态字典。
    """
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if os.name != "nt":
        temporary.chmod(0o600)
    temporary.replace(path)


def main() -> int:
    """校验运行身份与配置，按模式调度服务检查并汇总安全证据。

    Returns:
        本次调用通过时为零，检查失败时为一，发现报告属于其他运行时为二。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", type=Path, required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--mode", choices=("prepare", "check-after-restart", "cleanup", "probe"), required=True)
    parser.add_argument("--services", default=",".join(CHECKS))
    parser.add_argument("--endpoint-file", type=Path,
                        help="Optional JSON mapping service names to loopback TCP ports and retention_period")
    args = parser.parse_args()
    # 禁用第三方日志，避免 HTTP 原文、认证错误或连接串绕过脱敏报告输出。
    logging.disable(logging.CRITICAL)
    if not re.fullmatch(r"lisops-verify-[a-z0-9]{6,32}", args.project):
        parser.error("project must be an isolated lisops-verify- project name")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,95}", args.run_id):
        parser.error("invalid run-id")
    selected = args.services.split(",")
    if not selected or any(item not in CHECKS for item in selected) or len(set(selected)) != len(selected):
        parser.error("services must be a unique comma-separated subset of " + ",".join(CHECKS))

    started = time.monotonic()
    invocation = {"mode": args.mode, "started_at": dt.datetime.now(dt.timezone.utc).isoformat(),
                  "services": selected, "checks": []}
    document = {"schema_version": 1, "project": args.project, "run_id": args.run_id, "invocations": []}
    state_path = args.report.with_suffix(args.report.suffix + ".state.json")
    state = {"project": args.project, "run_id": args.run_id, "fixtures": {}}
    try:
        if args.report.exists():
            existing = json.loads(args.report.read_text(encoding="utf-8"))
            if existing.get("project") != args.project or existing.get("run_id") != args.run_id:
                print(json.dumps({"passed": False, "error_code": "report_identity_mismatch"}))
                return 2
            document = existing
        if state_path.exists():
            state = json.loads(state_path.read_text(encoding="utf-8"))
            if state.get("project") != args.project or state.get("run_id") != args.run_id:
                raise ValueError("state identity mismatch")
        endpoints = json.loads(args.endpoint_file.read_text(encoding="utf-8")) if args.endpoint_file else {}
        for name, value in endpoints.items():
            if name == "retention_period":
                if not re.fullmatch(r"[0-9]+(?:[dmy]|h)?", str(value)):
                    raise ValueError("invalid retention_period")
            elif name not in DEFAULT_PORTS or isinstance(value, bool) or not 1 <= int(value) <= 65535:
                raise ValueError("invalid endpoint port")
        ctx = Context(load_env(args.env_file), args.project, args.run_id, args.mode, state, endpoints)
        for service in selected:
            service_started = time.monotonic()
            try:
                CHECKS[service](ctx)
            except CheckFailure:
                pass
            except Exception as error:
                # 只保留异常类型，异常消息、堆栈和原始响应可能含有凭据。
                ctx.results.append({"service": service, "check": "protocol_operation",
                                    "passed": False, "evidence": {"error_type": type(error).__name__}})
            invocation.setdefault("service_elapsed_ms", {})[service] = round(
                (time.monotonic() - service_started) * 1000)
            if args.mode in ("prepare", "cleanup"):
                write_json(state_path, state)
        invocation["checks"] = ctx.results
    except Exception as error:
        invocation["checks"].append({"service": "runner", "check": "configuration",
                                     "passed": False, "evidence": {"error_type": type(error).__name__}})
    invocation["passed"] = bool(invocation["checks"]) and all(
        item["passed"] for item in invocation["checks"])
    invocation["elapsed_ms"] = round((time.monotonic() - started) * 1000)
    document["invocations"].append(invocation)
    document["passed"] = all(item["passed"] for item in document["invocations"])
    write_json(args.report, document)
    print(json.dumps({"mode": args.mode, "services": selected, "passed": invocation["passed"],
                      "checks": len(invocation["checks"]), "report": str(args.report)}, ensure_ascii=False))
    return 0 if invocation["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
