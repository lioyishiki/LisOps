"""基础设施检查公共模块：管理隔离运行身份、连接配置和脱敏断言。"""

from __future__ import annotations

import hashlib
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from functools import cached_property
from pathlib import Path
from typing import Any


DEFAULT_PORTS = {
    "postgres": 15432,
    "redis": 16379,
    "rabbitmq": 15673,
    "rabbitmq_management": 15672,
    "nacos_console": 18080,
    "nacos": 18848,
    "nacos_grpc": 19848,
    "victoriametrics": 18428,
    "minio": 19000,
    "minio_console": 19001,
}


class CheckFailure(Exception):
    """表示断言失败；断言名称已记录在报告中。"""


# 为合成数据计算摘要，作为不暴露原文的对比证据。
def digest(value: bytes | str) -> str:
    return hashlib.sha256(value.encode() if isinstance(value, str) else value).hexdigest()


# 读取字面量环境配置，保留值内等号和引号内井号，不执行变量展开。
def load_env(path: Path) -> dict[str, str]:
    result = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, value = line.partition("=")
        if not separator or not re.fullmatch(r"[A-Z][A-Z0-9_]*", key):
            raise ValueError("invalid environment file format")
        if len(value) >= 2 and value[0] == value[-1] and value[0] in "\"'":
            value = value[1:-1]
        result[key] = value
    return result


# 在有限超时和响应大小内请求本地服务，保留 HTTP 错误状态用于断言。
def request(url: str, *, method: str = "GET", data: bytes | None = None,
            headers: dict[str, str] | None = None) -> tuple[int, bytes]:
    # 本地协议流量禁用环境代理，确保检查连接到指定的本机服务。
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with opener.open(req, timeout=15) as response:
            return response.status, response.read(2 * 1024 * 1024)
    except urllib.error.HTTPError as response:
        return response.code, response.read(2 * 1024 * 1024)


# 将服务响应字节解码为 JSON 值。
def json_body(body: bytes) -> Any:
    return json.loads(body.decode("utf-8"))


# 保存一次隔离协议检查的配置、夹具状态及允许公开的证据。
@dataclass
class Context:
    env: dict[str, str]
    project: str
    run_id: str
    mode: str
    state: dict[str, Any]
    endpoints: dict[str, Any] = field(default_factory=dict)
    results: list[dict[str, Any]] = field(default_factory=list)

    # 从项目与运行标识派生稳定的夹具命名空间。
    @property
    def token(self) -> str:
        return digest(self.project + "/" + self.run_id)[:24]

    # 生成本轮检查可识别的合成二进制负载。
    @property
    def payload(self) -> bytes:
        return ("lisops-infrastructure-check:" + self.token).encode("ascii")

    # 按需读取锁定镜像版本，避免检查时漂移到其它版本。
    @cached_property
    def image_lock(self) -> dict[str, Any]:
        path = Path(__file__).resolve().parents[3] / "deploy/local/images.lock.json"
        return json.loads(path.read_text(encoding="utf-8-sig"))

    # 获取指定服务在镜像清单中锁定的版本字段。
    def expected_version(self, service: str, field: str = "version") -> str:
        return str(self.image_lock["services"][service][field])

    # 读取必需的私有配置，缺失时只暴露变量名。
    def secret(self, key: str) -> str:
        value = self.env.get(key, "")
        if not value:
            raise ValueError("missing environment variable: " + key)
        return value

    # 选择显式覆盖端口或约定的本地映射端口。
    def port(self, service: str) -> int:
        return int(self.endpoints.get(service, DEFAULT_PORTS[service]))

    # 组合仅指向本机回环地址的服务 URL。
    def url(self, service: str, path: str = "") -> str:
        return f"http://127.0.0.1:{self.port(service)}{path}"

    # 记录调用方明确选择的证据，断言失败后终止当前服务检查。
    def check(self, service: str, name: str, passed: bool, **evidence: Any) -> None:
        # 仅接收调用方挑选的协议属性、标识和摘要，禁止带入连接串或凭据原文。
        self.results.append({"service": service, "check": name,
                             "passed": bool(passed), "evidence": evidence})
        if not passed:
            raise CheckFailure(name)

    # 获取当前服务的独立夹具状态。
    def fixture(self, service: str) -> dict[str, Any]:
        return self.state.setdefault("fixtures", {}).setdefault(service, {})

    # 确认本轮已准备夹具，避免重启检查读取不属于本轮的数据。
    def require_prepared(self, service: str) -> dict[str, Any]:
        fixture = self.fixture(service)
        self.check(service, "prepared_fixture_exists", fixture.get("prepared") is True)
        return fixture

    # 记录夹具已准备及其可重用的身份信息。
    def mark_prepared(self, service: str, **identity: Any) -> None:
        self.fixture(service).update(prepared=True, **identity)

    # 在单调时钟的有限期限内轮询可见性条件。
    def wait_until(self, callback, *, timeout: float = 5, interval: float = .1) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if callback():
                return True
            time.sleep(interval)
        return False


# 将表单参数编码为 HTTP 请求字节。
def form(values: dict[str, Any]) -> bytes:
    return urllib.parse.urlencode(values).encode("utf-8")
