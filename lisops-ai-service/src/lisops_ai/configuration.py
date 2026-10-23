import ipaddress
import os
import re
from dataclasses import dataclass
from pathlib import Path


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

    def validate(self) -> None:
        # Boundaries: zero/negative ports, last valid port, overflow; local/public binds.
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
