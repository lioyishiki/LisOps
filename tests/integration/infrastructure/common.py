"""Shared configuration and redacted assertions for infrastructure checks."""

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
    """An assertion failed; the assertion name is already in the report."""


def digest(value: bytes | str) -> str:
    return hashlib.sha256(value.encode() if isinstance(value, str) else value).hexdigest()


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


def request(url: str, *, method: str = "GET", data: bytes | None = None,
            headers: dict[str, str] | None = None) -> tuple[int, bytes]:
    # Local traffic must never inherit a workstation HTTP proxy.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(url, data=data, method=method, headers=headers or {})
    try:
        with opener.open(req, timeout=15) as response:
            return response.status, response.read(2 * 1024 * 1024)
    except urllib.error.HTTPError as response:
        return response.code, response.read(2 * 1024 * 1024)


def json_body(body: bytes) -> Any:
    return json.loads(body.decode("utf-8"))


@dataclass
class Context:
    env: dict[str, str]
    project: str
    run_id: str
    mode: str
    state: dict[str, Any]
    endpoints: dict[str, Any] = field(default_factory=dict)
    results: list[dict[str, Any]] = field(default_factory=list)

    @property
    def token(self) -> str:
        return digest(self.project + "/" + self.run_id)[:24]

    @property
    def payload(self) -> bytes:
        return ("lisops-infrastructure-check:" + self.token).encode("ascii")

    @cached_property
    def image_lock(self) -> dict[str, Any]:
        path = Path(__file__).resolve().parents[3] / "deploy/local/images.lock.json"
        return json.loads(path.read_text(encoding="utf-8-sig"))

    def expected_version(self, service: str, field: str = "version") -> str:
        return str(self.image_lock["services"][service][field])

    def secret(self, key: str) -> str:
        value = self.env.get(key, "")
        if not value:
            raise ValueError("missing environment variable: " + key)
        return value

    def port(self, service: str) -> int:
        return int(self.endpoints.get(service, DEFAULT_PORTS[service]))

    def url(self, service: str, path: str = "") -> str:
        return f"http://127.0.0.1:{self.port(service)}{path}"

    def check(self, service: str, name: str, passed: bool, **evidence: Any) -> None:
        # Callers pass only explicitly chosen protocol properties, IDs and hashes.
        self.results.append({"service": service, "check": name,
                             "passed": bool(passed), "evidence": evidence})
        if not passed:
            raise CheckFailure(name)

    def fixture(self, service: str) -> dict[str, Any]:
        return self.state.setdefault("fixtures", {}).setdefault(service, {})

    def require_prepared(self, service: str) -> dict[str, Any]:
        fixture = self.fixture(service)
        self.check(service, "prepared_fixture_exists", fixture.get("prepared") is True)
        return fixture

    def mark_prepared(self, service: str, **identity: Any) -> None:
        self.fixture(service).update(prepared=True, **identity)

    def wait_until(self, callback, *, timeout: float = 5, interval: float = .1) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if callback():
                return True
            time.sleep(interval)
        return False


def form(values: dict[str, Any]) -> bytes:
    return urllib.parse.urlencode(values).encode("utf-8")
