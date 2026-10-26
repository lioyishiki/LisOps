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


def digest(value: bytes | str) -> str:
    """为合成数据计算摘要，作为不暴露原文的对比证据。

    Args:
        value: 需要比较完整性的合成文本或二进制负载。

    Returns:
        输入字节的六十四位十六进制 SHA-256 摘要。
    """
    return hashlib.sha256(value.encode() if isinstance(value, str) else value).hexdigest()


def load_env(path: Path) -> dict[str, str]:
    """读取字面量环境配置，保留值内等号和引号内井号，不执行变量展开。

    Args:
        path: 需要按字面量读取的私有环境文件路径。

    Returns:
        环境变量名称到字面量字符串值的映射，不执行变量展开。

    Raises:
        ValueError: 非空配置行缺少等号，或变量名格式不合法。
    """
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


def request(url: str, *, method: str = "GET", data: bytes | None = None,
            headers: dict[str, str] | None = None) -> tuple[int, bytes]:
    # 本地协议流量禁用环境代理，确保检查连接到指定的本机服务。
    """在有限超时和响应大小内请求本地服务，保留 HTTP 错误状态用于断言。

    Args:
        url: 本次请求实际访问的 URL。
        method: 当前 HTTP 请求使用的方法名称。
        data: 直接发送的请求体字节；None 表示没有请求体。
        headers: 附加到当前 HTTP 请求的头字段；未指定时不附加额外字段。

    Returns:
        HTTP 整数状态码与最多两 MiB 的响应字节二元组；HTTP 错误也按相同格式返回。
    """
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with opener.open(req, timeout=15) as response:
            return response.status, response.read(2 * 1024 * 1024)
    except urllib.error.HTTPError as response:
        return response.code, response.read(2 * 1024 * 1024)


def json_body(body: bytes) -> Any:
    """将服务响应字节解码为 JSON 值。

    Args:
        body: 服务返回的 UTF-8 JSON 响应字节。

    Returns:
        JSON 解码得到的字典、数组或其他合法 JSON 值。

    Raises:
        UnicodeDecodeError: 响应不是有效 UTF-8。
        json.JSONDecodeError: 响应文本不是有效 JSON。
    """
    return json.loads(body.decode("utf-8"))


@dataclass
class Context:
    """保存一次隔离协议检查的配置、夹具状态及允许公开的证据。

    Attributes:
        env: 只在运行时读取的私有环境变量映射。
        project: 本次隔离 Compose 项目标识。
        run_id: 本次协议检查的稳定运行标识。
        mode: 准备、重启后检查、清理或探测模式。
        state: 本次运行的夹具身份与准备状态。
        endpoints: 显式覆盖的本机端口和保留期配置。
        results: 只含调用方挑选证据的断言结果列表。
    """

    env: dict[str, str]
    project: str
    run_id: str
    mode: str
    state: dict[str, Any]
    endpoints: dict[str, Any] = field(default_factory=dict)
    results: list[dict[str, Any]] = field(default_factory=list)

    @property
    def token(self) -> str:
        """从项目与运行标识派生稳定的夹具命名空间。

        Returns:
            由项目名与运行标识派生的二十四位摘要前缀。
        """
        return digest(self.project + "/" + self.run_id)[:24]

    @property
    def payload(self) -> bytes:
        """生成本轮检查可识别的合成二进制负载。

        Returns:
            带本次 token 的 ASCII 合成负载字节。
        """
        return ("lisops-infrastructure-check:" + self.token).encode("ascii")

    @cached_property
    def image_lock(self) -> dict[str, Any]:
        """按需读取锁定镜像版本，避免检查时漂移到其它版本。

        Returns:
            从 images.lock.json 读取并缓存的镜像版本字典。
        """
        path = Path(__file__).resolve().parents[3] / "deploy/local/images.lock.json"
        return json.loads(path.read_text(encoding="utf-8-sig"))

    def expected_version(self, service: str, field: str = "version") -> str:
        """获取指定服务在镜像清单中锁定的版本字段。

        Args:
            service: 镜像锁定清单中的服务名称。
            field: 所需版本字段名称，默认读取 version。

        Returns:
            指定锁定字段对应的字符串。
        """
        return str(self.image_lock["services"][service][field])

    def secret(self, key: str) -> str:
        """读取必需的私有配置，缺失时只暴露变量名。

        Args:
            key: 当前协议检查必需的私有环境变量名称。

        Returns:
            已配置且非空的秘密值；调用方不得直接写入报告。

        Raises:
            ValueError: 指定环境变量缺失或为空；错误只包含变量名。
        """
        value = self.env.get(key, "")
        if not value:
            raise ValueError("missing environment variable: " + key)
        return value

    def port(self, service: str) -> int:
        """选择显式覆盖端口或约定的本地映射端口。

        Args:
            service: DEFAULT_PORTS 中定义的服务或控制台名称。

        Returns:
            显式覆盖端口或该服务的默认本机映射端口。
        """
        return int(self.endpoints.get(service, DEFAULT_PORTS[service]))

    def url(self, service: str, path: str = "") -> str:
        """组合仅指向本机回环地址的服务 URL。

        Args:
            service: 用于选择本机映射端口的服务名称。
            path: 直接附加到回环服务地址后的请求路径。

        Returns:
            使用 HTTP 与 127.0.0.1 的本机服务 URL。
        """
        return f"http://127.0.0.1:{self.port(service)}{path}"

    def check(self, service: str, name: str, passed: bool, **evidence: Any) -> None:
        # 仅接收调用方挑选的协议属性、标识和摘要，禁止带入连接串或凭据原文。
        """记录调用方明确选择的证据，断言失败后终止当前服务检查。

        Args:
            service: 当前断言所属的基础设施服务名称。
            name: 写入报告的固定检查名称。
            passed: 当前断言是否成立。
            **evidence: 调用方明确挑选的安全证据字段，不能传入原始凭据或连接串。

        Raises:
            CheckFailure: 断言不成立；失败名称与所选证据已经追加到 results。
        """
        self.results.append({"service": service, "check": name,
                             "passed": bool(passed), "evidence": evidence})
        if not passed:
            raise CheckFailure(name)

    def fixture(self, service: str) -> dict[str, Any]:
        """获取当前服务的独立夹具状态。

        Args:
            service: 本次状态中需要读取或初始化的服务名称。

        Returns:
            可就地更新的该服务专属夹具状态字典。
        """
        return self.state.setdefault("fixtures", {}).setdefault(service, {})

    def require_prepared(self, service: str) -> dict[str, Any]:
        """确认本轮已准备夹具，避免重启检查读取不属于本轮的数据。

        Args:
            service: 必须已经完成夹具准备的服务名称。

        Returns:
            已确认 prepared 标记为 True 的服务夹具状态。

        Raises:
            CheckFailure: 该服务没有属于当前运行的已准备夹具。
        """
        fixture = self.fixture(service)
        self.check(service, "prepared_fixture_exists", fixture.get("prepared") is True)
        return fixture

    def mark_prepared(self, service: str, **identity: Any) -> None:
        """记录夹具已准备及其可重用的身份信息。

        Args:
            service: 本次完成夹具准备的服务名称。
            **identity: 后续重启检查需要复用的夹具身份和负载摘要。
        """
        self.fixture(service).update(prepared=True, **identity)

    def wait_until(self, callback, *, timeout: float = 5, interval: float = .1) -> bool:
        """在单调时钟的有限期限内轮询可见性条件。

        Args:
            callback: 无参数条件函数，返回真值代表目标状态已可见。
            timeout: 等待当前操作完成的最长秒数。
            interval: 相邻轮询之间等待的秒数。

        Returns:
            截止时间前观察到条件成立时为 True，否则为 False。
        """
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if callback():
                return True
            time.sleep(interval)
        return False


def form(values: dict[str, Any]) -> bytes:
    """将表单参数编码为 HTTP 请求字节。

    Args:
        values: 需要编码为表单字段的名称和值映射。

    Returns:
        URL 编码后的 UTF-8 表单请求字节。
    """
    return urllib.parse.urlencode(values).encode("utf-8")
