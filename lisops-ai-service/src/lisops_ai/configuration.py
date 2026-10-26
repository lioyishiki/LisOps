# AI 服务配置边界：校验运行模式、TLS 材料与部署环境。
import ipaddress
import os
import re
from dataclasses import dataclass
from pathlib import Path


# AI 服务启动配置：区分运行模式、部署环境以及双向 TLS 身份材料。
@dataclass(frozen=True)
class ServerConfiguration:
    profile: str
    host: str
    port: int
    certificate: Path | None = None
    private_key: Path | None = None
    client_ca: Path | None = None
    allowed_client: str = "lisops-control-plane"
    environment: str = "local"

    # 校验端口、部署环境和 TLS 边界；明文只可绑定回环地址，生产模式必须提供证书。
    def validate(self) -> None:
        # 边界包含零或负端口、最大合法端口、端口溢出，以及回环和公开监听地址。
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


# 从环境变量构建并校验启动配置，秘密内容仅通过文件路径引用。
def configuration_from_environment() -> ServerConfiguration:
    # 将可选秘密文件环境变量转为路径；未配置时保留空值交给模式校验。
    def secret_path(name: str) -> Path | None:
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
