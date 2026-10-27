"""通过真实 Java API 捕获四类只读诊断证据；未配置平台时不执行端到端。"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import ssl
import sys
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

SOURCES = {
    "process": ("PROCESS_SNAPSHOT", "os-process"),
    "log": ("LOG_WINDOW", None),
    "vm": ("METRICS", "victoriametrics"),
    "actualChanges": ("RECENT_CHANGES", "platform-changes"),
}
MAX_RESPONSE = 524288


class EvidenceFailure(Exception):
    """标识缺来源或独立预期失败，不输出服务响应及凭据。"""


class NoRedirect(HTTPRedirectHandler):
    """禁止携带会话的请求被重定向到其他来源。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        """拒绝所有重定向，防止 Cookie 或 CSRF 泄露。

        Args:
            req: 原始请求。
            fp: 重定向响应体。
            code: HTTP 重定向状态码。
            msg: HTTP 状态说明。
            headers: 响应头。
            newurl: 重定向目标。

        Raises:
            EvidenceFailure: 任何重定向均拒绝。
        """
        raise EvidenceFailure("HTTP_REDIRECT_REJECTED")


def require(condition: bool, reason: str) -> None:
    """将所有预期变为不可通过优化禁用的明确断言。

    Args:
        condition: 独立预期是否满足。
        reason: 不含来源原文或凭据的固定失败原因。

    Raises:
        EvidenceFailure: 预期不满足。
    """
    if not condition:
        raise EvidenceFailure(reason)


def utc(value: str) -> datetime:
    """只接受显式 UTC 的 RFC3339 时间，保留时区语义。

    Args:
        value: 以 Z 结尾的来源时间。

    Returns:
        带 UTC 时区的时间对象。

    Raises:
        EvidenceFailure: 时间不是显式 UTC。
        ValueError: 时间格式不合法。
    """
    require(isinstance(value, str) and value.endswith("Z"), "UTC_TIME_REQUIRED")
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def timestamp(value: datetime) -> str:
    """输出平台支持的 UTC 毫秒时间。

    Args:
        value: 调用方产生的 UTC 时间。

    Returns:
        UTC RFC3339 毫秒字符串。
    """
    return value.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def data_bytes(encoded: bytes) -> tuple[object, bytes]:
    """提取 HTTP data 的实际 UTF-8 字节，禁止重序列化后冒充对象哈希。

    Args:
        encoded: 有界 HTTP 响应原始字节。

    Returns:
        解析后的 data 与其实际 UTF-8 字节。

    Raises:
        EvidenceFailure: API 失败或缺少合法 data 字段。
        ValueError: UTF-8 或 JSON 格式不合法。
    """
    text = encoded.decode("utf-8")
    decoder = json.JSONDecoder()
    envelope = json.loads(text)
    require(isinstance(envelope, dict) and envelope.get("code") == "OK", "API_NOT_OK")
    position = text.index("{") + 1
    while position < len(text):
        position += len(text[position:]) - len(text[position:].lstrip())
        key, position = decoder.raw_decode(text, position)
        position += len(text[position:]) - len(text[position:].lstrip())
        require(text[position] == ":", "API_ENVELOPE_INVALID")
        position += 1
        position += len(text[position:]) - len(text[position:].lstrip())
        start = position
        value, position = decoder.raw_decode(text, position)
        if key == "data":
            return value, text[start:position].encode("utf-8")
        position += len(text[position:]) - len(text[position:].lstrip())
        require(text[position] == ",", "API_DATA_MISSING")
        position += 1
    raise EvidenceFailure("API_DATA_MISSING")


class JavaApi:
    """仅调用既有受控 Java API，不直接访问 VM、PG、MinIO 或 Agent。"""

    def __init__(self, configuration: dict):
        """要求 TLS 主机名及可信根验证，且禁止重定向。

        Args:
            configuration: 外部受保护配置中的平台地址、会话与可信根。

        Raises:
            EvidenceFailure: 地址或会话头不符合固定边界。
            OSError: 可信根文件不能读取或不能建立 TLS 上下文。
        """
        self.base = configuration["baseUrl"].rstrip("/")
        parsed = urlsplit(self.base)
        require(parsed.scheme == "https" and parsed.hostname and not parsed.username
                and not parsed.password and not parsed.query and not parsed.fragment
                and parsed.path in ("", "/"), "HTTPS_ORIGIN_REQUIRED")
        self.headers = {"Cookie": configuration["cookie"], "Origin": configuration["origin"],
                        "X-CSRF-Token": configuration["csrfToken"], "Content-Type": "application/json"}
        require(all(isinstance(value, str) and value and "\r" not in value and "\n" not in value
                    for value in self.headers.values()), "SESSION_HEADERS_REQUIRED")
        context = ssl.create_default_context(cafile=configuration.get("caFile"))
        self.opener = build_opener(NoRedirect(), HTTPSHandler(context=context))

    def request(self, path: str, payload: dict | None = None) -> tuple[object, bytes]:
        """有界读取一次请求；任何非成功响应或来源缺失均使捕获失败。

        Args:
            path: 固定 Java API 路由。
            payload: 批准的类型化查询；为空时发 GET。

        Returns:
            解析后的 data 及保持原编码的 data 字节。

        Raises:
            EvidenceFailure: 响应超限、重定向或业务错误。
            HTTPError: HTTP 非成功状态。
            URLError: TLS 或网络连接失败。
        """
        body = None if payload is None else json.dumps(payload, allow_nan=False).encode("utf-8")
        request = Request(self.base + path, body, self.headers, method="GET" if body is None else "POST")
        with self.opener.open(request, timeout=15) as response:
            encoded = response.read(MAX_RESPONSE + 1)
        require(len(encoded) <= MAX_RESPONSE, "API_RESPONSE_TOO_LARGE")
        return data_bytes(encoded)


def read_configuration(path: Path) -> dict:
    """从仓库外或被忽略的 .local 加载会话和真实预期，拒绝受跟踪位置。

    Args:
        path: 受保护的外部配置路径。

    Returns:
        已检查身份和必要独立预期的配置。

    Raises:
        EvidenceFailure: 配置位置不安全或缺少独立预期。
        OSError: 配置文件不可读。
        ValueError: JSON 或 UUID 格式不合法。
        KeyError: 必需配置字段缺失。
    """
    root = Path(__file__).resolve().parents[3]
    resolved = path.resolve()
    require(not resolved.is_relative_to(root) or resolved.is_relative_to(root / ".local"),
            "CONFIG_MUST_BE_EXTERNAL_OR_LOCAL_IGNORED")
    configuration = json.loads(resolved.read_text(encoding="utf-8"))
    for field in ("hostId", "agentId"):
        uuid.UUID(configuration[field])
    require(configuration["expected"]["process"]["name"], "REAL_PROCESS_EXPECTATION_REQUIRED")
    require(configuration["expected"]["log"]["marker"], "REAL_LOG_EXPECTATION_REQUIRED")
    require(configuration["expected"]["actualChanges"]["changeId"], "REAL_CHANGE_EXPECTATION_REQUIRED")
    require(configuration["expected"]["log"]["forbiddenSecrets"], "REDACTION_SENTINELS_REQUIRED")
    return configuration


def validate_metadata(metadata: dict, content: dict, raw: bytes, configuration: dict, name: str) -> None:
    """核对不可变 hash、来源、主机、接收时刻、七天 TTL 及真实连接身份。

    Args:
        metadata: Java API 返回的引用元数据。
        content: 私有对象的完整冻结来源。
        raw: HTTP data 的真实字节。
        configuration: 调用前准备的身份及来源配置。
        name: 四类来源中的固定名称。

    Raises:
        EvidenceFailure: 身份、来源、哈希、对象大小或 TTL 不符。
        ValueError: 来源时间格式不合法。
        KeyError: 必需协议字段缺失。
    """
    evidence_type, source = SOURCES[name]
    require(metadata["hostId"] == configuration["hostId"] == content["hostId"], "HOST_MISMATCH")
    require(metadata["evidenceType"] == evidence_type == content["evidenceType"], "TYPE_MISMATCH")
    expected_source = configuration["logSourceId"] if name == "log" else source
    require(metadata["source"] == expected_source == content["source"], "SOURCE_MISMATCH")
    require(hashlib.sha256(raw).hexdigest() == metadata["sha256"] and len(raw) == metadata["objectSize"],
            "ARCHIVED_OBJECT_HASH_OR_SIZE_MISMATCH")
    received, expires = utc(metadata["receivedAt"]), utc(metadata["expiresAt"])
    require(expires - received == timedelta(days=7) and expires > datetime.now(timezone.utc), "TTL_INVALID")
    require(metadata["collectedAt"] == content["collectedAt"] and metadata["receivedAt"] == content["receivedAt"]
            and content["status"] == "AVAILABLE" and content["reason"] == "OK", "SOURCE_METADATA_INVALID")
    if name in ("process", "log"):
        require(metadata["agentId"] == configuration["agentId"] == content["agentId"]
                and metadata["connectionEpoch"] > 0, "REAL_AGENT_BINDING_REQUIRED")


def validate_source(content: dict, configuration: dict, name: str) -> None:
    """按调用前独立给定的预期核对真实内容，不能用实际结果生成预期。

    Args:
        content: 通过元数据校验的冻结来源对象。
        configuration: 包含独立进程、日志、数值和变更预期的配置。
        name: 四类来源中的固定名称。

    Raises:
        EvidenceFailure: 真实来源不满足独立预期或出现未脱敏哨兵。
        KeyError: 必需内容字段或预期缺失。
    """
    result, expected = content["content"], configuration["expected"][name]
    if name == "process":
        matches = [entry for entry in result["processes"] if entry["name"] == expected["name"]
                   and ("pid" not in expected or entry["pid"] == expected["pid"])]
        require(matches and any(entry["cpuPercent"] is not None and math.isfinite(entry["cpuPercent"])
                               and entry["cpuPercent"] >= expected.get("minCpuPercent", 0) for entry in matches),
                "EXPECTED_REAL_PROCESS_NOT_FOUND")
        require(result["cpuNormalization"] == "MACHINE_CAPACITY_PERCENT" and result["logicalCores"] > 0,
                "PROCESS_NORMALIZATION_INVALID")
    elif name == "log":
        text = "\n".join(line["text"] for line in result["lines"])
        require(expected["marker"] in text and all(secret not in text for secret in expected["forbiddenSecrets"]),
                "LOG_MARKER_OR_REDACTION_FAILED")
        require(len(result["lines"]) <= 200 and len(json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) <= 65536,
                "LOG_LIMIT_EXCEEDED")
    elif name == "vm":
        points = [point for series in result["series"] if series["series"] == configuration["metricSeries"]
                  for point in series["points"]]
        require(points and all(math.isfinite(point["value"]) for point in points)
                and any(expected["min"] <= point["value"] <= expected["max"] for point in points),
                "EXPECTED_CONFIRMED_VM_VALUE_MISSING")
    else:
        matches = [change for change in result["changes"] if change["changeId"] == expected["changeId"]]
        require(matches and all(matches[0].get(field) == expected[field]
                                for field in ("actorId", "action", "outcome", "correlationId")),
                "EXPECTED_ACTUAL_PLATFORM_CHANGE_MISSING")


def capture(configuration: dict, output: Path) -> None:
    """请求四类来源、归档引用重读并写出可离线复核的原始对象与 manifest。

    Args:
        configuration: 已读取的外部会话、身份和独立预期。
        output: 仓库外或被忽略的私有输出目录。

    Raises:
        EvidenceFailure: 权限、引用重读或任一来源断言失败。
        OSError: 本地输出写入失败。
        HTTPError: Java API 返回非成功状态。
        URLError: TLS 或网络连接失败。
    """
    root = Path(__file__).resolve().parents[3]
    resolved = output.resolve()
    require(not resolved.is_relative_to(root) or resolved.is_relative_to(root / ".build")
            or resolved.is_relative_to(root / ".local"), "OUTPUT_MUST_BE_PRIVATE")
    api = JavaApi(configuration)
    session, _ = api.request("/api/v1/auth/session")
    require({"evidence:read", "metric:read"}.issubset(set(session["permissions"])), "REQUIRED_PERMISSION_MISSING")
    now = datetime.now(timezone.utc)
    start, end = timestamp(now - timedelta(minutes=5)), timestamp(now - timedelta(seconds=1))
    queries = {
        "process": {"queryType": "PROCESS_SNAPSHOT", "collection": {"evidenceType": "PROCESS_SNAPSHOT", "limit": 100, "sampleWindowMs": 500}},
        "log": {"queryType": "LOG_WINDOW", "collection": {"evidenceType": "LOG_WINDOW", "sourceId": configuration["logSourceId"], "start": start, "end": end, "limit": 200}},
        "vm": {"queryType": "METRICS", "metrics": {"agentId": configuration["agentId"], "series": [configuration["metricSeries"]], "from": start, "to": end, "stepSeconds": 15, "aggregation": "RAW"}},
        "actualChanges": {"queryType": "RECENT_CHANGES", "from": start, "to": end},
    }
    output.mkdir(parents=True, exist_ok=True)
    require(not (output / "manifest.json").exists(), "OUTPUT_ALREADY_CAPTURED")
    manifest = {"status": "CAPTURED", "scope": "FOUR_SOURCE_CAPTURE_ONLY", "capturedAt": timestamp(now),
                "hostId": configuration["hostId"], "authenticatedUserId": session["userId"], "sources": {}}
    for name, query in queries.items():
        result, _ = api.request(f"/api/v1/hosts/{configuration['hostId']}/diagnostic-query", query)
        require(result["status"] == "AVAILABLE" and result["evidence"], "REAL_SOURCE_UNAVAILABLE")
        metadata = result["evidence"]
        reread, _ = api.request(f"/api/v1/evidence/{metadata['evidenceId']}")
        require(reread == metadata, "METADATA_CHANGED_ON_REREAD")
        content, raw = api.request(f"/api/v1/evidence/{metadata['evidenceId']}/content")
        validate_metadata(metadata, content, raw, configuration, name)
        validate_source(content, configuration, name)
        (output / f"{name}.json").write_bytes(raw)
        manifest["sources"][name] = {"file": f"{name}.json", "metadata": metadata}
    (output / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print("CAPTURED: four real sources; full acceptance was not evaluated")


def verify(configuration: dict, manifest_path: Path) -> None:
    """复算所有来源字节及独立预期；缺一个来源或改一个字节即失败。

    Args:
        configuration: 原始独立预期，不从 fixture 反向生成。
        manifest_path: 私有捕获结果的 manifest 路径。

    Raises:
        EvidenceFailure: 来源不全、路径、hash 或内容预期失败。
        OSError: manifest 或任一 fixture 缺失/不可读。
        ValueError: manifest 或 fixture JSON 不合法。
    """
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    require(set(manifest["sources"]) == set(SOURCES), "FOUR_REAL_SOURCES_REQUIRED")
    for name, fixture in manifest["sources"].items():
        require(fixture["file"] == f"{name}.json", "FIXTURE_PATH_INVALID")
        raw = (manifest_path.parent / fixture["file"]).read_bytes()
        content = json.loads(raw)
        validate_metadata(fixture["metadata"], content, raw, configuration, name)
        validate_source(content, configuration, name)
    print("VERIFIED: captured objects and independent expectations; full acceptance was not evaluated")


def main() -> int:
    """显式选择捕获或离线复核，所有缺配置、缺来源和断言失败均退出非零。

    Returns:
        成功返回零，配置、来源或断言失败返回二。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify", type=Path)
    arguments = parser.parse_args()
    try:
        configuration = read_configuration(arguments.config)
        require(bool(arguments.output) != bool(arguments.verify), "CHOOSE_CAPTURE_OR_VERIFY")
        if arguments.verify:
            verify(configuration, arguments.verify)
        else:
            capture(configuration, arguments.output)
        return 0
    except EvidenceFailure as failure:
        print("FAILED: " + str(failure), file=sys.stderr)
        return 2
    except (OSError, ValueError, KeyError, TypeError, HTTPError, URLError):
        print("FAILED: missing configuration/source or evidence assertion; inspect private environment", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
