"""AI 服务配置边界：校验运行模式、TLS 材料与部署环境。"""
import ipaddress
import os
import re
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class ServerConfiguration:
    """AI 服务启动配置：区分运行模式、部署环境以及双向 TLS 身份材料。

    Attributes:
        profile: 本地、测试或生产运行模式。
        host: 服务监听 IP 地址。
        port: 一至六万五千五百三十五之间的 gRPC 端口。
        certificate: 生产服务端证书文件；非生产模式可不配置。
        private_key: 与服务端证书配对的私钥文件。
        client_ca: 验证客户端证书的 CA 文件。
        allowed_client: 生产模式允许的客户端证书公共名称。
        environment: 日志记录的部署环境，与 profile 独立。
    """

    profile: str
    host: str
    port: int
    certificate: Path | None = None
    private_key: Path | None = None
    client_ca: Path | None = None
    allowed_client: str = "lisops-control-plane"
    environment: str = "local"

    def validate(self) -> None:
        # 边界包含零或负端口、最大合法端口、端口溢出，以及回环和公开监听地址。
        """校验端口、部署环境和 TLS 边界；明文只可绑定回环地址，生产模式必须提供证书。

        Raises:
            ValueError: 运行模式、端口、环境名称、回环监听或生产 TLS 材料不符合约束。
        """
        if self.profile not in {"local", "test", "production"}:
            raise ValueError("LISOPS_AI_PROFILE: local, test or production required")
        if not 1 <= self.port <= 65535:
            raise ValueError("LISOPS_AI_PORT: must be within 1..65535")
        if re.fullmatch(r"[a-z][a-z0-9-]{0,31}", self.environment) is None:
            raise ValueError("LISOPS_ENVIRONMENT: must match [a-z][a-z0-9-]{0,31}")
        if self.profile in {"local", "test"}:
            if not ipaddress.ip_address(self.host).is_loopback:
                raise ValueError("LISOPS_AI_HOST: plaintext requires loopback")
        elif not all((self.certificate, self.private_key, self.client_ca)):
            raise ValueError("LISOPS_AI_TLS: certificate, key and client CA required")


def configuration_from_environment() -> ServerConfiguration:
    """从环境变量构建并校验启动配置，秘密内容仅通过文件路径引用。

    Returns:
        校验通过的 ServerConfiguration；生产模式是默认运行模式。

    Raises:
        ValueError: 端口不能转换为整数，或组合后的启动配置不满足安全约束。
    """
    def secret_path(name: str) -> Path | None:
        """将可选秘密文件环境变量转为路径；未配置时保留空值交给模式校验。

        Args:
            name: 保存可选秘密文件路径的环境变量名称。

        Returns:
            配置的 Path；环境变量未设置或为空时返回 None。
        """
        configured_path = os.environ.get(name)
        return Path(configured_path) if configured_path else None

    try:
        port = int(os.environ.get("LISOPS_AI_PORT", "50051"))
    except ValueError:
        raise ValueError("LISOPS_AI_PORT: integer required") from None
    configuration = ServerConfiguration(
        profile=os.environ.get("LISOPS_AI_PROFILE", "production"),
        host=os.environ.get("LISOPS_AI_HOST", "127.0.0.1"),
        port=port,
        certificate=secret_path("LISOPS_AI_CERTIFICATE_FILE"),
        private_key=secret_path("LISOPS_AI_PRIVATE_KEY_FILE"),
        client_ca=secret_path("LISOPS_AI_CLIENT_CA_FILE"),
        environment=os.environ.get("LISOPS_ENVIRONMENT", "local"),
    )
    configuration.validate()
    return configuration
