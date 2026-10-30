"""通过真实 Java API 运行只读证据拒绝矩阵，不自动修改主机、连接或存储。"""

from __future__ import annotations

import argparse
import importlib.util
import json
import sys
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError


def capture_module():
    """加载相邻捕获器，共享 TLS、元数据和精确哈希边界。

    Returns:
        仓库内已存在的四来源捕获模块。

    Raises:
        ImportError: 捕获器源码或加载器缺失。
    """
    path = Path(__file__).resolve().parents[1] / "diagnostic_evidence_real" / "run.py"
    specification = importlib.util.spec_from_file_location("lisops_evidence_capture", path)
    if specification is None or specification.loader is None:
        raise ImportError("EVIDENCE_CAPTURE_MODULE_MISSING")
    module = importlib.util.module_from_spec(specification)
    specification.loader.exec_module(module)
    return module


CAPTURE = capture_module()


def rejection_cases(configuration: dict) -> list[dict]:
    """构造无副作用的非法请求，命令字段只含不执行的拒绝哨兵。

    Args:
        configuration: 真实授权主机、无权主机及已批准日志来源。

    Returns:
        每项含独立名称、固定路由、负载和预期状态的拒绝矩阵。

    Raises:
        KeyError: 缺少真实无权主机配置。
        ValueError: 无权主机 UUID 格式不合法。
        EvidenceFailure: 无权主机与已授权主机相同。
    """
    host = configuration["hostId"]
    forbidden = str(uuid.UUID(configuration["rejections"]["forbiddenHostId"]))
    CAPTURE.require(forbidden != host, "FORBIDDEN_HOST_MUST_DIFFER")
    route = f"/api/v1/hosts/{host}/diagnostic-query"
    process = {"queryType": "PROCESS_SNAPSHOT", "collection": {"evidenceType": "PROCESS_SNAPSHOT", "limit": 100}}
    now = datetime.now(timezone.utc)
    log = {"queryType": "LOG_WINDOW", "collection": {"evidenceType": "LOG_WINDOW", "sourceId": configuration["logSourceId"],
           "start": CAPTURE.timestamp(now - timedelta(minutes=16)), "end": CAPTURE.timestamp(now - timedelta(seconds=1)), "limit": 200}}
    return [
        {"name": "crossHost", "path": f"/api/v1/hosts/{forbidden}/diagnostic-query", "payload": process, "statuses": [403, 404]},
        {"name": "extraCommandField", "path": route, "payload": {**process, "command": "FORBIDDEN_TEST_FIELD"}, "statuses": [400]},
        {"name": "invalidLogWindow", "path": route, "payload": log, "statuses": [400]},
        {"name": "processLimit101", "path": route, "payload": {**process, "collection": {"evidenceType": "PROCESS_SNAPSHOT", "limit": 101}}, "statuses": [400]},
        {"name": "sampleWindow249", "path": route, "payload": {**process, "collection": {"evidenceType": "PROCESS_SNAPSHOT", "sampleWindowMs": 249}}, "statuses": [400]},
        {"name": "logLimit201", "path": route, "payload": {"queryType": "LOG_WINDOW", "collection": {**log["collection"], "start": CAPTURE.timestamp(now - timedelta(minutes=5)), "limit": 201}}, "statuses": [400]},
        {"name": "unknownEvidence", "path": f"/api/v1/evidence/{uuid.uuid4()}", "payload": None, "statuses": [404]},
    ]


def expect_rejection(api, case: dict) -> dict:
    """只把预先规定的真实 HTTP 拒绝视为观察成功，网络错误和 5xx 不算拒绝证据。

    Args:
        api: 启用完整 TLS 验证的 Java API 客户端。
        case: 包含路由、负载、预期状态的固定用例。

    Returns:
        不含请求原文或凭据的用例状态与公开业务码。

    Raises:
        EvidenceFailure: 返回成功、错误状态不符或错误信封无效。
        URLError: TLS 或网络连接失败。
    """
    try:
        api.request(case["path"], case["payload"])
    except HTTPError as rejected:
        with rejected:
            raw = rejected.read(CAPTURE.MAX_RESPONSE + 1)
        CAPTURE.require(rejected.code in case["statuses"] and len(raw) <= CAPTURE.MAX_RESPONSE, "UNEXPECTED_HTTP_REJECTION")
        envelope = json.loads(raw)
        CAPTURE.require(isinstance(envelope, dict) and isinstance(envelope.get("code"), str)
                        and envelope["code"] != "OK" and envelope.get("data") is None, "INVALID_REJECTION_ENVELOPE")
        return {"case": case["name"], "httpStatus": rejected.code, "code": envelope["code"], "observed": "REJECTED"}
    raise CAPTURE.EvidenceFailure("INVALID_REQUEST_WAS_ACCEPTED")


def wrong_hash_reference(api, configuration: dict) -> dict:
    """读取真实引用并在本地篡改摘要，断言完整性校验明确拒绝，不修改云端对象。

    Args:
        api: 真实 Java API 客户端。
        configuration: 已存在的证据 UUID、来源名和独立主机预期。

    Returns:
        真实引用已读及本地错误摘要被拒绝的记录。

    Raises:
        EvidenceFailure: 真实引用不合法，或错误摘要未被拒绝。
        HTTPError: 真实引用不存在或当前用户无权读取。
        URLError: TLS 或网络连接失败。
    """
    options = configuration["rejections"]
    evidence_id = str(uuid.UUID(options["integrityEvidenceId"]))
    source = options["integritySource"]
    CAPTURE.require(source in CAPTURE.SOURCES, "INTEGRITY_SOURCE_INVALID")
    metadata, _ = api.request(f"/api/v1/evidence/{evidence_id}")
    content, raw = api.request(f"/api/v1/evidence/{evidence_id}/content")
    CAPTURE.validate_metadata(metadata, content, raw, configuration, source)
    changed = {**metadata, "sha256": "0" * 64 if metadata["sha256"] != "0" * 64 else "1" * 64}
    try:
        CAPTURE.validate_metadata(changed, content, raw, configuration, source)
    except CAPTURE.EvidenceFailure as rejected:
        CAPTURE.require(str(rejected) == "ARCHIVED_OBJECT_HASH_OR_SIZE_MISMATCH", "WRONG_HASH_REJECTED_FOR_OTHER_REASON")
        return {"case": "wrongHashLocalReference", "evidenceId": evidence_id, "observed": "REJECTED"}
    raise CAPTURE.EvidenceFailure("WRONG_HASH_WAS_ACCEPTED")


def execute(configuration: dict, output: Path) -> None:
    """运行无副作用拒绝矩阵，并把需要隔离注入的场景明确保留为未运行。

    Args:
        configuration: 受保护的真实平台配置。
        output: 仓库外或被忽略的私有 JSON 记录文件。

    Raises:
        EvidenceFailure: 配置、登录态、任一拒绝或哈希断言失败。
        OSError: 记录文件不可写。
        HTTPError: 基线会话或引用请求失败。
        URLError: TLS 或网络连接失败。
    """
    root = Path(__file__).resolve().parents[3]
    resolved = output.resolve()
    CAPTURE.require(not resolved.is_relative_to(root) or resolved.is_relative_to(root / ".build")
                    or resolved.is_relative_to(root / ".local"), "OUTPUT_MUST_BE_PRIVATE")
    api = CAPTURE.JavaApi(configuration)
    session, _ = api.request("/api/v1/auth/session")
    CAPTURE.require(session["csrfToken"] == configuration["csrfToken"], "CURRENT_CSRF_REQUIRED")
    observed = [expect_rejection(api, case) for case in rejection_cases(configuration)]
    observed.append(wrong_hash_reference(api, configuration))
    report = {"status": "OBSERVED_REJECTIONS", "scope": "READ_ONLY_REJECTION_MATRIX_ONLY", "observedAt": CAPTURE.timestamp(datetime.now(timezone.utc)),
              "observed": observed, "notRun": {name: "PLANNED" for name in ("epochReplacement", "deadlineExpiry", "symbolicOrHardLink", "permissionLoss", "storageFailure", "expiredObject")}}
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("OBSERVED_REJECTIONS: eight explicit cases; isolated injection cases remain PLANNED")


def main() -> int:
    """只在显式提供私有配置时访问平台，失败不输出敏感响应。

    Returns:
        矩阵完成返回零，缺配置或任一请求/断言失败返回二。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    try:
        execute(CAPTURE.read_configuration(arguments.config), arguments.output)
        return 0
    except CAPTURE.EvidenceFailure as failure:
        print("FAILED: " + str(failure), file=sys.stderr)
        return 2
    except (OSError, ValueError, KeyError, TypeError, HTTPError, URLError):
        print("FAILED: rejection matrix configuration, source or assertion", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
