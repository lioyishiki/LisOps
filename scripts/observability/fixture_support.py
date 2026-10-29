"""为隔离指标工具提供固定身份、严格本机边界和有界 HTTP，不包含生产回填入口。"""

from __future__ import annotations

import hashlib
import ipaddress
import json
import re
import subprocess
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HISTORY_VERSION = "lisops-host-history-v2"


def valid_entity_id(candidate: object) -> bool:
    """检查实体 ID 是否为正 int64 的规范十进制字符串。

    Args:
        candidate: 来自外部配置或历史流的未信任字段。
    Returns:
        仅规范字符串且没有精度损失、别名或溢出时为真。
    """
    return (isinstance(candidate, str) and re.fullmatch(r"[1-9][0-9]{0,18}", candidate) is not None
            and int(candidate) <= 9223372036854775807)


class FixtureError(Exception):
    """表示固定错误码，不允许原始令牌、配置或 HTTP 正文进入错误输出。"""


class NoRedirect(urllib.request.HTTPRedirectHandler):
    """拒绝将携带 fixture 令牌的请求重定向到其他地址。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        """停止重定向，令原调用以固定 HTTP 失败返回。

        Args:
            req: urllib 原始请求。
            fp: 原始响应流。
            code: 重定向 HTTP 状态码。
            msg: 原始状态消息。
            headers: 原始响应头。
            newurl: 不允许访问的重定向目标。
        Returns:
            None，让 urllib 将重定向按失败处理。
        """
        return None


def document(path: Path) -> dict:
    """读取本地 JSON 配置，不在异常中暴露配置内容。

    Args:
        path: 外部 JSON 文件路径。
    Returns:
        解析后的 JSON 对象。
    Raises:
        FixtureError: 文件不可读或 JSON 无效。
    """
    try:
        decoded = json.loads(path.read_text(encoding="utf-8-sig"))
    except (OSError, ValueError) as failure:
        raise FixtureError("FIXTURE_DOCUMENT_UNAVAILABLE") from failure
    if not isinstance(decoded, dict):
        raise FixtureError("FIXTURE_DOCUMENT_OBJECT_REQUIRED")
    return decoded


def isolated_config(path: Path) -> dict:
    """只接受调用者明确声明独占隔离身份的外部配置。

    Args:
        path: 不受版本控制的配置路径。
    Returns:
        明确声明隔离及身份独占的配置。
    Raises:
        FixtureError: 文件无效或缺少隔离声明。
    """
    configuration = document(path)
    if configuration.get("isolatedFixture") is not True or configuration.get("exclusiveFixtureIdentity") is not True:
        raise FixtureError("ISOLATED_FIXTURE_REQUIRED")
    return configuration


def loopback_endpoint(endpoint: str) -> str:
    """只允许显式回环 IP，禁止 DNS、URL 凭据和非 HTTP(S) 协议。

    Args:
        endpoint: 不含凭据的服务根地址。
    Returns:
        删除末尾斜杠的回环地址。
    Raises:
        FixtureError: 地址不是明确的回环 HTTP(S) 根地址。
    """
    if not isinstance(endpoint, str):
        raise FixtureError("LOOPBACK_ENDPOINT_REQUIRED")
    try:
        parsed = urllib.parse.urlsplit(endpoint)
        permitted = ipaddress.ip_address(parsed.hostname or "").is_loopback
    except ValueError as failure:
        raise FixtureError("LOOPBACK_ENDPOINT_REQUIRED") from failure
    if not permitted or parsed.scheme not in {"http", "https"} or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise FixtureError("LOOPBACK_ENDPOINT_REQUIRED")
    return endpoint.rstrip("/")


def exchange(endpoint: str, path: str, body: bytes | None = None, headers: dict | None = None) -> bytes:
    """以有界请求连接隔离服务。

    Args:
        endpoint: 明确的回环服务根地址。
        path: 工具构造的固定相对路径和查询。
        body: 原始 POST 正文，为空时发送 GET。
        headers: 本地外部配置提供的必要请求头。
    Returns:
        不超过十六 MiB 的实际响应字节。
    Raises:
        FixtureError: 地址、请求、响应状态或大小不符合要求。
    """
    request = urllib.request.Request(loopback_endpoint(endpoint) + path, data=body, headers=headers or {})
    return exchange_request(request)


def exchange_request(request: urllib.request.Request) -> bytes:
    """共享禁止代理和重定向的有界传输，供明确指定 HTTP 方法的调用复用。

    Args:
        request: 由本工具从已验证回环服务构造的 HTTP 请求。
    Returns:
        不超过十六 MiB 的真实响应字节。
    Raises:
        FixtureError: HTTP 不可用、状态失败或正文超限。
    """
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    try:
        with opener.open(request, timeout=12) as response:
            payload = response.read(16 * 1024 * 1024 + 1)
    except (OSError, urllib.error.HTTPError) as failure:
        raise FixtureError("FIXTURE_HTTP_UNAVAILABLE") from failure
    if len(payload) > 16 * 1024 * 1024:
        raise FixtureError("FIXTURE_RESPONSE_LIMIT")
    return payload


def json_exchange(endpoint: str, path: str, body: dict | None, headers: dict) -> dict:
    """编码真正 HTTP 输入并读取 JSON；调用者必须验证业务结果。

    Args:
        endpoint: 明确的回环服务根地址。
        path: 固定业务相对路径。
        body: 真实请求对象，空时执行 GET。
        headers: 必要身份和来源头。
    Returns:
        实际 HTTP JSON 响应。
    Raises:
        FixtureError: 连接、大小、状态或 JSON 无效。
    """
    encoded = None if body is None else json.dumps(body, separators=(",", ":"), allow_nan=False).encode()
    try:
        return json.loads(exchange(endpoint, path, encoded, {"Content-Type": "application/json", **headers}))
    except ValueError as failure:
        raise FixtureError("FIXTURE_JSON_INVALID") from failure


def digest(canonical: str) -> str:
    """使用与服务端一致的 UTF-8 SHA-256 计算点和内容身份。

    Args:
        canonical: 已规范化的身份或内容文本。
    Returns:
        小写十六进制 SHA-256。
    """
    return hashlib.sha256(canonical.encode()).hexdigest()


def docker_fixture(container: str) -> dict:
    """在任何容器操作前检查专属 fixture 标签，避免操作共享服务。

    Args:
        container: 专用容器名。
    Returns:
        Docker 实际返回的容器描述。
    Raises:
        FixtureError: 名称无效、容器不存在或缺少专属标签。
        OSError: Docker 可执行程序无法启动。
    """
    if not container or any(character not in "abcdefghijklmnopqrstuvwxyz0123456789_-" for character in container):
        raise FixtureError("FIXTURE_CONTAINER_INVALID")
    inspected = subprocess.run(["docker", "inspect", container], capture_output=True, check=False, text=True)
    try:
        configuration = json.loads(inspected.stdout)[0]
        labelled = (configuration["Config"].get("Labels") or {}).get("io.lisops.fixture") == "observability"
    except (ValueError, KeyError, IndexError, TypeError) as failure:
        raise FixtureError("FIXTURE_CONTAINER_REQUIRED") from failure
    if inspected.returncode or not labelled:
        raise FixtureError("FIXTURE_CONTAINER_REQUIRED")
    return configuration


def fixture_endpoint(container: str, endpoint: str, container_port: int) -> str:
    """确认回环端口确实属于已标记隔离容器，避免标签与实际目标错配。

    Args:
        container: 专属 fixture 容器。
        endpoint: 明确回环服务地址。
        container_port: 该组件固定容器内部端口。
    Returns:
        已与 Docker 实际端口映射核对的地址。
    Raises:
        FixtureError: 容器标签、地址或端口映射不一致。
        OSError: Docker 无法执行。
    """
    checked = loopback_endpoint(endpoint)
    inspected = docker_fixture(container)
    parsed = urllib.parse.urlsplit(checked)
    mappings = inspected["NetworkSettings"]["Ports"].get(f"{container_port}/tcp") or []
    if not any(mapping["HostIp"] in {"127.0.0.1", "::1"} and int(mapping["HostPort"]) == parsed.port for mapping in mappings):
        raise FixtureError("FIXTURE_ENDPOINT_CONTAINER_MISMATCH")
    return checked


def api_payload(response: dict):
    """只有标准成功信封可以解包，不把空响应或错误当成成功。

    Args:
        response: 实际 HTTP 返回的标准信封。
    Returns:
        成功信封中的业务载荷，可以为空。
    Raises:
        FixtureError: 响应没有明确成功业务码。
    """
    if response.get("code") != "OK" or "data" not in response:
        raise FixtureError("FIXTURE_API_REJECTED")
    return response["data"]
