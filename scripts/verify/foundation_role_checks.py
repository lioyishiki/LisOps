"""验证角色隔离、配置优先级与受保护的运行契约。"""
from __future__ import annotations

from http.client import HTTPResponse
import json
import os
import re
import secrets
import shutil
import socket
import subprocess
import time
import urllib.error
import urllib.request

from verify_infrastructure import ROOT, VerificationFailure, write_json


INSTANCES = (
    ("api-gateway", "api-gateway", 18081),
    ("control-plane", "control-plane", 18082),
    ("agent-gateway", "agent-gateway", 18083),
    ("task-worker", "task-worker", 18084),
    ("control-plane-b", "control-plane", 18085),
)
CRITICAL = {
    "api-gateway": {"registry", "redis"},
    "agent-gateway": {"registry", "redis"},
    "control-plane": {"registry", "redis", "database", "broker"},
    "task-worker": {"registry", "database", "broker"},
}
PROBES = {
    "api-gateway": {"registry", "redis"},
    "agent-gateway": {"registry", "redis"},
    "control-plane": {"registry", "redis", "database", "broker", "ai", "objects", "metrics"},
    "task-worker": {"registry", "redis", "database", "broker"},
}
ENVELOPE = {"code", "message", "data", "requestId", "traceId"}
ERROR_MARKERS = ("synthetic_sql", "synthetic_secret", "third_party_token")


def require(condition: bool, reason: str) -> None:
    """断言验收条件成立，否则抛出可公开记录的固定失败原因。

    Args:
        condition: 本次验收断言是否成立。
        reason: 断言失败时写入公开报告的固定错误码，不应包含秘密或原始响应。

    Raises:
        VerificationFailure: 断言不成立，以传入的固定原因码终止当前检查。
    """
    if not condition:
        raise VerificationFailure(reason)


class RoleChecks:
    """验证多角色隔离、配置优先级、管理鉴权、发现身份和独立生命周期。"""

    def _role_report(self, filename, details, started):
        """给角色检查结果补运行标识与耗时，再保存对应报告。

        Args:
            filename: 写入本次报告目录的 JSON 文件名。
            details: 该组检查实际取得的结构化证据。
            started: 该组检查开始时的单调时钟秒数，用于计算耗时。

        Returns:
            已补充运行标识、通过状态和耗时并写入文件的报告。
        """
        result = {"status": "PASS", "runId": self.run_id,
                  "elapsedSeconds": round(time.monotonic() - started, 3), **details}
        write_json(self.report_dir / filename, result)
        return result

    def _exchange(self, port, path, body=None, headers=None, method=None, raw=None):
        """发送有界本地 HTTP 请求，保留错误状态、原始响应和规范化头用于契约检查。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。
            path: 当前请求使用的原始 HTTP 路径。
            body: 需要 JSON 编码的请求体；None 表示没有请求体。
            headers: 附加到当前 HTTP 请求的头字段；未指定时不附加额外字段。
            method: 当前 HTTP 请求使用的方法名称。
            raw: 直接发送的原始请求体字节；提供时优先于 body 的 JSON 编码。

        Returns:
            整数状态码、原始响应字节和键已小写的响应头三元组。
        """
        encoded = raw if raw is not None else json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=encoded,
            headers={"Content-Type": "application/json", **(headers or {})}, method=method)
        try:
            response = urllib.request.urlopen(request, timeout=4)
        except urllib.error.HTTPError as failure:
            response = failure
        with response:
            return response.code, response.read(), {key.lower(): value for key, value in response.headers.items()}

    def _role_json(self, port, path, body=None, *, authorized=False, method=None, headers=None):
        """按需附加诊断凭据，并把角色 HTTP 响应解析为 JSON。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。
            path: 角色 HTTP API 路径。
            body: 需要 JSON 编码的请求体；None 表示没有请求体。
            authorized: 是否附加本次诊断令牌，以检查授权或匿名行为。
            method: 当前 HTTP 请求使用的方法名称。
            headers: 附加到当前 HTTP 请求的头字段；未指定时不附加额外字段。

        Returns:
            整数状态码和已解码的 JSON 响应二元组。
        """
        request_headers = dict(headers or {})
        if authorized:
            request_headers["X-Lisops-Diagnostic-Token"] = self.runtime_environment["LISOPS_DIAGNOSTIC_TOKEN"]
        status, encoded, _ = self._exchange(port, path, body, request_headers, method)
        return status, json.loads(encoded)

    def _check_envelope(self, document):
        """严格校验公共响应字段集合及请求、追踪标识格式。

        Args:
            document: 待确认只包含五个约定字段的公共响应信封。
        """
        require(isinstance(document, dict) and set(document) == ENVELOPE, "HTTP_ENVELOPE_FIELDS_DRIFTED")
        require(isinstance(document["code"], str) and isinstance(document["message"], str), "HTTP_ERROR_CONTRACT_TYPES_INVALID")
        require(isinstance(document["requestId"], str)
                and re.fullmatch("[a-zA-Z0-9._-]{1,64}", document["requestId"]) is not None,
                "HTTP_REQUEST_ID_INVALID")
        require(isinstance(document["traceId"], str) and re.fullmatch("[0-9a-f]{32}", document["traceId"]) is not None
                and document["traceId"] != "0" * 32, "HTTP_TRACE_ID_INVALID")

    def _credential_values(self):
        """收集本次环境与运行时秘密，供日志和响应泄露检查使用。

        Returns:
            当前环境及额外登记的非空秘密值集合。
        """
        values = {value for name, value in {**self.environment, **self.runtime_environment}.items()
                  if value and re.search("PASSWORD|PASS$|TOKEN|SECRET|ACCESS_KEY|IDENTITY_VALUE", name)}
        return values | getattr(self, "additional_secrets", set())

    def _no_credentials(self, text):
        """断言待报告文本不包含本次任何已知凭据。

        Args:
            text: 待检查是否泄漏当前已知凭据的响应或日志文本。

        Raises:
            VerificationFailure: 文本包含当前已知秘密，公开内容脱敏约束被破坏。
        """
        require(not any(value in text for value in self._credential_values()), "ROLE_RUNTIME_CREDENTIAL_LEAK")

    def _log_text(self, name):
        """读取指定自有角色进程的日志文本。

        Args:
            name: 本次进程登记表中的角色实例名称。

        Returns:
            刷新当前日志流后读取的完整 UTF-8 日志文本。
        """
        return self.processes[name][2].read_text(encoding="utf-8", errors="replace")

    def _diagnostic_at(self, port):
        """鉴权读取角色诊断，并限制可公开的依赖状态与注册错误码字段。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            已经核对字段边界的 dependencies 和 registryCode 诊断数据。
        """
        status, response = self._role_json(port, "/internal/diagnostics", authorized=True)
        require(status == 200, "ROLE_AUTHENTICATED_DIAGNOSTICS_FAILED")
        self._check_envelope(response)
        data = response["data"]
        require(isinstance(data, dict) and set(data) == {"dependencies", "registryCode"}, "DIAGNOSTIC_FIELD_ALLOWLIST_DRIFTED")
        require(set(data["dependencies"]) <= set().union(*PROBES.values())
                and set(data["dependencies"].values()) <= {"UP", "DOWN"}, "DIAGNOSTIC_DEPENDENCY_DETAILS_EXPOSED")
        require(data["registryCode"] in {"NOT_REGISTERED", "NONE", "AUTH_REJECTED", "GRPC_UNAVAILABLE",
                                         "DEREGISTRATION_FAILED", "CLIENT_SHUTDOWN_FAILED"}, "REGISTRY_ERROR_CODE_UNBOUNDED")
        self._no_credentials(json.dumps(response))
        return data

    def _identity_at(self, name, role, port):
        """核对角色、独立实例标识和版本，避免请求误达其他进程。

        Args:
            name: 本次进程登记表中的角色实例名称。
            role: 实例对应的 api-gateway、control-plane、agent-gateway 或 task-worker 角色名称。
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            已经与响应匹配的角色、环境、实例标识和版本字典。
        """
        status, response = self._role_json(port, "/api/v1/identity")
        require(status == 200, "ROLE_IDENTITY_UNAVAILABLE")
        self._check_envelope(response)
        expected = {"role": role, "instanceId": self.fixture_environment + "-" + name, "version": "0.1.0-SNAPSHOT"}
        require(response["data"] == expected, "ROLE_IDENTITY_OR_VERSION_MISMATCH")
        return expected

    def _startup_identity_logged(self, name, role):
        """在结构化启动日志中查找与当前实例和版本完全一致的身份事件。

        Args:
            name: 本次进程登记表中的角色实例名称。
            role: 实例对应的 api-gateway、control-plane、agent-gateway 或 task-worker 角色名称。

        Returns:
            存在本次实例和版本完全匹配的结构化启动事件时为 True。
        """
        for line in self._log_text(name).splitlines():
            if not line.startswith("{"):
                continue
            try:
                event = json.loads(line)
            except json.JSONDecodeError:
                continue
            if (event.get("event") == "service.started" and event.get("service") == role
                    and event.get("instanceId") == self.fixture_environment + "-" + name
                    and event.get("serviceVersion") == "0.1.0-SNAPSHOT"):
                return True
        return False

    def _control_plane_instances(self, port=18082):
        """读取精确控制面发现列表，检查元数据完整且实例标识不重复。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            经元数据及重复标识校验的控制面 instanceId 到实例记录映射。
        """
        status, response = self._role_json(port, "/internal/foundation/discovery", {}, authorized=True)
        require(status == 200, "EXACT_DISCOVERY_HTTP_FAILED")
        self._check_envelope(response)
        instances = response["data"]["instances"]
        require(isinstance(instances, list), "DISCOVERY_INSTANCES_NOT_A_LIST")
        for instance in instances:
            require(set(instance) == {"role", "instanceId", "version"}
                    and instance["role"] == "control-plane" and instance["version"] == "0.1.0-SNAPSHOT",
                    "NACOS_INSTANCE_METADATA_INCOMPLETE")
        identifiers = [instance["instanceId"] for instance in instances]
        require(len(identifiers) == len(set(identifiers)), "NACOS_DUPLICATE_INSTANCE_ID")
        return {instance["instanceId"]: instance for instance in instances}

    def _expected_control_planes(self, *names):
        """按本次环境与实例名生成预期发现标识集合。

        Args:
            *names: 预期控制面实例名；未提供时使用本次两个默认控制面实例。

        Returns:
            由本次环境与实例名拼成的完整 instanceId 集合。
        """
        return {self.fixture_environment + "-" + name for name in (names or ("control-plane", "control-plane-b"))}

    def _discovery_equals(self, expected, port=18082):
        """比较实际与预期实例集合，避免仅靠实例数量掩盖错误注册。

        Args:
            expected: 预期的完整控制面 instanceId 集合。
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            观察端返回的实例标识集合与预期完全相同时为 True。
        """
        return set(self._control_plane_instances(port)) == expected

    def _registry_has_instance(self, role, name):
        """查询本次环境的指定角色注册，判断精确实例身份是否存在。

        Args:
            role: 实例对应的 api-gateway、control-plane、agent-gateway 或 task-worker 角色名称。
            name: 本次进程登记表中的角色实例名称。

        Returns:
            指定角色的本次精确实例身份已注册时为 True。
        """
        identifier = self.fixture_environment + "-" + name
        return any(instance.get("metadata", {}).get("instanceId") == identifier for instance in self.nacos_instances(role))

    @staticmethod
    def _port_open(port):
        """以短连接检查回环端口是否已经监听。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            能够建立短回环 TCP 连接时为 True，否则为 False。
        """
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=.15):
                return True
        except OSError:
            return False

    def configuration_negatives(self):
        """验证无效配置和端口冲突及时拒绝，并检查原服务及秘密未受影响。

        Returns:
            配置缺失、来源优先级和非法取值被拒绝的报告。
        """
        started = time.monotonic()
        cases = []
        definitions = (
            ("missing-db", {"LISOPS_DB_URL": ""}, "lisops.database.url"),
            ("negative-timeout", {"LISOPS_AI_DEADLINE": "-1ms"}, "lisops.ai.deadline"),
            ("invalid-ai", {"LISOPS_AI_TARGET": "arbitrary-invalid-target"}, "lisops.ai.target"),
            ("negative-port", {"LISOPS_HTTP_PORT": "-1"}, "lisops.http.port"),
            ("empty-secret", {"LISOPS_DB_PASSWORD": ""}, "lisops.database.password"),
            ("placeholder-secret", {"LISOPS_DB_PASSWORD": "<SYNTHETIC_PLACEHOLDER_PASSWORD>"}, "lisops.database.password"),
        )
        require(not self._port_open(18086), "CONFIGURATION_TEST_PORT_ALREADY_BOUND")
        for name, overrides, field in definitions:
            case_started = time.monotonic()
            process = self.start_role("control-plane", 18086, name, overrides)
            listened = False
            try:
                deadline = time.monotonic() + 30
                while process.poll() is None and time.monotonic() < deadline:
                    listened |= self._port_open(18086)
                    time.sleep(.05)
                code = process.poll()
                log = self._log_text(name)
            finally:
                self.stop_process(name)
            require(code is not None and code != 0, "INVALID_CONFIGURATION_DID_NOT_FAIL_PROMPTLY")
            require(not listened and "Tomcat started on port" not in log and "Netty started on port" not in log,
                    "INVALID_CONFIGURATION_LISTENED_FOR_REQUESTS")
            require("Invalid configuration: " + field in log, "INVALID_CONFIGURATION_FIELD_DIAGNOSTIC_MISSING")
            self._no_credentials(log)
            cases.append({"case": name, "field": field, "exitCode": code, "acceptedTraffic": listened,
                          "fieldConstraintReported": True, "elapsedSeconds": round(time.monotonic() - case_started, 3)})
        original_pid = self.processes["api-gateway"][0].pid
        process = self.start_role("api-gateway", 18081, "duplicate-port")
        try:
            try:
                code = process.wait(timeout=45)
            except subprocess.TimeoutExpired:
                code = None
            log = self._log_text("duplicate-port")
        finally:
            self.stop_process("duplicate-port")
        require(code is not None and code != 0, "DUPLICATE_PORT_DID_NOT_FAIL")
        require("18081" in log and re.search("already in use|Address already in use|PortInUseException", log, re.I),
                "DUPLICATE_PORT_DIAGNOSTIC_MISSING")
        self._no_credentials(log)
        require(self.processes["api-gateway"][0].pid == original_pid and self.ready(18081),
                "DUPLICATE_PORT_REPLACED_OR_INTERRUPTED_ORIGINAL")
        self._identity_at("api-gateway", "api-gateway", 18081)
        cases.append({"case": "duplicate-port", "exitCode": code, "portReported": True, "originalPidUnchanged": True})
        precedence = self._configuration_target_precedence()
        return self._role_report("configuration-negative-report.json",
            {"cases": cases, "secretsPrinted": False, "targetPrecedence": precedence}, started)

    def _start_role_without_environment(self, name, port, overrides, removed):
        """通过显式子进程环境移除待测配置项；验收器及父进程环境保持不变。

        Args:
            name: 本次进程登记表中的角色实例名称。
            port: 本次角色实例的回环 HTTP 监听端口。
            overrides: 仅写入本次子进程环境的覆盖变量。
            removed: 仅从子进程环境移除的变量名集合。

        Returns:
            已登记所有权的子进程 Popen 实例。
        """
        require(name not in self.processes, "DUPLICATE_FILTERED_ROLE_PROCESS")
        artifact = ROOT / "lisops-server/lisops-control-plane/target/lisops-control-plane-0.1.0-SNAPSHOT.jar"
        require(artifact.is_file(), "CONFIGURATION_ROLE_ARTIFACT_MISSING")
        destination = self.workspace / (name + ".jar")
        shutil.copy2(artifact, destination)
        environment = {**os.environ, **self.environment, **self.runtime_environment,
                       "LISOPS_HTTP_PORT": str(port), "LISOPS_INSTANCE_ID": self.fixture_environment + "-" + name,
                       **overrides}
        for key in removed:
            environment.pop(key, None)
        generation = 1 + sum(entry["name"] == name for entry in self.process_history)
        log_path = self.workspace / (name + "-" + str(generation) + ".log")
        stream = log_path.open("wb")
        options = {"cwd": ROOT, "env": environment, "stdout": stream, "stderr": subprocess.STDOUT}
        if os.name == "nt":
            options["creationflags"] = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
        else:
            options["start_new_session"] = True
        try:
            process = subprocess.Popen([str(self.java), "-Xmx192m", "-XX:MaxDirectMemorySize=64m", "-jar", str(destination)], **options)
        except OSError:
            stream.close()
            raise
        self.processes[name] = (process, stream, log_path)
        self.process_history.append({"name": name, "pid": process.pid, "path": log_path, "process": process})
        return process

    def _ai_diagnose_count(self, port):
        """读取指定 AI 实例的 Diagnose 累计次数，验证实际路由目标。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            该实例 Diagnose RPC 的累计调用次数浮点值。
        """
        status, encoded = self.http(f"http://127.0.0.1:{port}/metrics")
        require(status == 200, "CONFIGURATION_AI_METRICS_UNAVAILABLE")
        return sum(float(line.rsplit(" ", 1)[1]) for line in encoded.decode().splitlines()
                   if line.startswith("lisops_ai_rpc_requests_total{") and 'rpc="Diagnose"' in line)

    def _configuration_target_precedence(self):
        """通过两套 AI 端点的真实调用增量验证文件配置与环境变量优先级。

        Returns:
            环境变量对注册发现与 AI 目标选择优先级的检查证据。
        """
        self.start_process("ai-config-a", [self.ai_python, "-m", "lisops_ai.runtime.server"],
                           {"LISOPS_AI_PORT": "50053", "LISOPS_AI_RUNTIME_PORT": "50054"})
        records = []
        try:
            self.wait_for(lambda: self.http("http://127.0.0.1:50054/readyz")[0] == 200, 30)
            configuration = self.workspace / "ai-target-precedence.properties"
            configuration.write_text("lisops.ai.target=http://127.0.0.1:50053\n", encoding="utf-8")
            for case, target, removed in (("file-without-environment", "A", {"LISOPS_AI_TARGET"}),
                                           ("environment-overrides-file", "B", set())):
                name = "config-file-target" if target == "A" else "config-env-target"
                overrides = {"SPRING_CONFIG_ADDITIONAL_LOCATION": configuration.as_uri(),
                             "LISOPS_AI_TARGET": "http://127.0.0.1:50051"}
                self._start_role_without_environment(name, 18086, overrides, removed)
                try:
                    self.wait_for(lambda: self.ready(18086), 120)
                    before = {"A": self._ai_diagnose_count(50054), "B": self._ai_diagnose_count(50052)}
                    trace_id, request_id = secrets.token_hex(16), "config-" + secrets.token_hex(8)
                    status, response = self._role_json(18086, "/foundation/ai/diagnose", {"caseType": "CPU", "delayMs": 0},
                        headers={"traceparent": "00-" + trace_id + "-" + secrets.token_hex(8) + "-01", "X-Request-Id": request_id})
                    require(status == 200 and response["traceId"] == trace_id and response["requestId"] == request_id
                            and response["data"]["capability"] == "SYNTHETIC_ONLY", "CONFIGURED_AI_TARGET_CALL_FAILED")
                    after = {"A": self._ai_diagnose_count(50054), "B": self._ai_diagnose_count(50052)}
                    increments = {endpoint: after[endpoint] - before[endpoint] for endpoint in before}
                    require(increments == {"A": int(target == "A"), "B": int(target == "B")},
                            "AI_TARGET_PRECEDENCE_DID_NOT_ROUTE_EXCLUSIVELY")
                    expected_log, other_log = ("ai-config-a", "ai-service") if target == "A" else ("ai-service", "ai-config-a")
                    self.wait_for(lambda: trace_id in self._log_text(expected_log), 5)
                    require(trace_id not in self._log_text(other_log), "UNSELECTED_AI_TARGET_RECEIVED_REQUEST")
                    records.append({"case": case, "fileTarget": "A", "environmentTarget": None if removed else "B",
                                    "observedTarget": target, "diagnoseIncrements": increments,
                                    "requestId": request_id, "traceId": trace_id, "otherTargetReceivedTrace": False})
                finally:
                    self.stop_process(name)
                self.wait_for(lambda: self._discovery_equals(self._expected_control_planes()), 60)
        finally:
            self.stop_process("ai-config-a")
        return {"actualRpcCalls": 2, "cases": records, "configurationFileIgnored": True}

    def registry_negatives(self):
        """验证错误认证和仅 gRPC 断连的注册失败、恢复及既有实例身份稳定性。

        Returns:
            注册中心认证、gRPC 链路和精确环境隔离的负例报告。
        """
        started = time.monotonic()
        expected = self._expected_control_planes()
        self.wait_for(lambda: self._discovery_equals(expected), 60)
        before = self._control_plane_instances()
        wrong = "SYNTHETIC_INVALID_NACOS_PASSWORD_" + secrets.token_hex(8)
        self.start_role("agent-gateway", 18086, "registry-wrong-auth", {"LISOPS_NACOS_PASSWORD": wrong})
        auth_started = time.monotonic()
        try:
            self.wait_for(lambda: self.http("http://127.0.0.1:18086/livez")[0] == 200, 60)
            self.wait_for(lambda: self._diagnostic_at(18086)["registryCode"] == "AUTH_REJECTED", 45)
            require(not self.ready(18086), "NACOS_WRONG_AUTH_REPORTED_READY")
            require(not self._registry_has_instance("agent-gateway", "registry-wrong-auth"),
                    "NACOS_WRONG_AUTH_INSTANCE_WAS_REGISTERED")
            auth = {"case": "wrong-credentials", "instanceId": self.fixture_environment + "-registry-wrong-auth",
                    "diagnosticCode": self._diagnostic_at(18086)["registryCode"], "readiness": 503,
                    "elapsedSeconds": round(time.monotonic() - auth_started, 3)}
            self._no_credentials(self._log_text("registry-wrong-auth"))
        finally:
            self.stop_process("registry-wrong-auth")
        require(self._discovery_equals(expected), "AUTH_REJECTION_ALTERED_VALID_NACOS_INSTANCES")
        self.proxies["registry-grpc"].disconnect()
        self.start_role("agent-gateway", 18086, "registry-blocked-grpc")
        grpc_started = time.monotonic()
        try:
            self.wait_for(lambda: self.http("http://127.0.0.1:18086/livez")[0] == 200, 60)
            self.wait_for(lambda: self._diagnostic_at(18086)["registryCode"] == "GRPC_UNAVAILABLE", 45)
            require(not self.ready(18086), "NACOS_BLOCKED_GRPC_REPORTED_READY")
            require(not self._registry_has_instance("agent-gateway", "registry-blocked-grpc"),
                    "NACOS_BLOCKED_GRPC_INSTANCE_WAS_REGISTERED")
            api_status, _ = self.http("http://127.0.0.1:28848/nacos/v3/admin/core/state/readiness")
            require(api_status == 200, "NACOS_HTTP_DID_NOT_SURVIVE_GRPC_ONLY_FAULT")
            self.proxies["registry-grpc"].reconnect()
            recovery_started = time.monotonic()
            self.wait_for(lambda: self.ready(18086) and self._diagnostic_at(18086)["registryCode"] == "NONE", 60)
            self.wait_for(lambda: self._registry_has_instance("agent-gateway", "registry-blocked-grpc"), 60)
            recovered_seconds = round(time.monotonic() - recovery_started, 3)
            require(recovered_seconds <= 60, "NACOS_REGISTRATION_RECOVERY_BUDGET_EXCEEDED")
            grpc = {"case": "grpc-only-disconnected", "instanceId": self.fixture_environment + "-registry-blocked-grpc",
                    "diagnosticCode": "GRPC_UNAVAILABLE", "httpReadinessDuringFault": api_status,
                    "readinessDuringFault": 503, "readinessAfterRecovery": 200,
                    "recoverySeconds": recovered_seconds, "elapsedSeconds": round(time.monotonic() - grpc_started, 3)}
        finally:
            self.proxies["registry-grpc"].reconnect()
            self.stop_process("registry-blocked-grpc")
        self.wait_for(lambda: all(self.ready(port) for _, _, port in INSTANCES) and self._discovery_equals(expected), 60)
        self.wait_for(lambda: not self._registry_has_instance("agent-gateway", "registry-blocked-grpc"), 60)
        after = self._control_plane_instances()
        require(before == after, "NACOS_NEGATIVE_CASES_CHANGED_VALID_INSTANCE_IDENTITIES")
        return self._role_report("nacos-runtime-compatibility.json",
            {"instancesBefore": list(before.values()), "instancesAfter": list(after.values()), "uniqueControlPlaneInstances": 2,
             "cases": [auth, grpc], "negativeFixturesExcludedFromControlPlane": True}, started)

    def http_openapi(self):
        """扩展基础响应检查，验证真实错误映射、响应信封与追踪传播。

        Returns:
            各角色默认 HTTP、响应信封和追踪头合同证据。
        """
        started = time.monotonic()
        original = super().http_openapi()
        cases, traces = [], []
        for role, port in (("api-gateway", 18081), ("control-plane", 18082)):
            definitions = (
                ("required", "/foundation/http/validate", {}, None, 400, "VALIDATION_REQUIRED"),
                ("blank", "/foundation/http/validate", {"label": " "}, None, 400, "VALIDATION_REQUIRED"),
                ("size", "/foundation/http/validate", {"label": "x" * 33}, None, 400, "VALIDATION_SIZE"),
                ("invalid-json", "/foundation/http/validate", None, b'{"label":', 400, "INVALID_ARGUMENT"),
                ("missing-route", "/foundation/http/unknown", None, None, 404, "NOT_FOUND"),
                ("conflict", "/foundation/http/conflict", {}, None, 409, "CONFLICT"),
                ("internal", "/foundation/http/failure", {}, None, 500, "INTERNAL_ERROR"),
                ("valid", "/foundation/http/validate", {"label": "synthetic"}, None, 200, "OK"),
            )
            for case, path, body, raw, expected_status, expected_code in definitions:
                case_started = time.monotonic()
                status, encoded, headers = self._exchange(port, path, body, raw=raw)
                response = json.loads(encoded)
                self._check_envelope(response)
                require(status == expected_status and response["code"] == expected_code, "LIVE_HTTP_ERROR_MAPPING_MISMATCH")
                require(headers.get("x-trace-id") == response["traceId"]
                        and headers.get("x-request-id") == response["requestId"], "HTTP_CONTEXT_HEADERS_DRIFTED")
                require(not any(marker in encoded.decode() for marker in ERROR_MARKERS), "INTERNAL_EXCEPTION_BODY_LEAK")
                self._no_credentials(encoded.decode())
                if expected_status >= 400:
                    require(response["data"] is None and not re.search("stacktrace|java\\.lang|jdbc:|SELECT ", encoded.decode(), re.I),
                            "HTTP_ERROR_EXPOSED_INTERNAL_DETAILS")
                elif case == "valid":
                    require(response["data"] == {"label": "synthetic"}, "VALIDATED_INPUT_ROUNDTRIP_DRIFTED")
                cases.append({"role": role, "case": case, "status": status, "code": response["code"],
                              "requestId": response["requestId"], "traceId": response["traceId"],
                              "elapsedSeconds": round(time.monotonic() - case_started, 3)})
            traces.extend(self._trace_contract_cases(role, port))
            log = self._log_text(role)
            require(not any(marker in log for marker in ERROR_MARKERS), "INTERNAL_EXCEPTION_LOG_LEAK")
            self._no_credentials(log)
        details = {"baseContracts": original, "liveCases": cases, "traceCases": traces,
                   "gatewayAndServiceErrorStatuses": [400, 404, 409, 500], "exceptionMarkerMatches": 0}
        return self._role_report("http-error-runtime-report.json", details, started)

    def _trace_contract_cases(self, role, port):
        """验证合法追踪延续、非法追踪替换和换行头不进入响应或日志。

        Args:
            role: 实例对应的 api-gateway、control-plane、agent-gateway 或 task-worker 角色名称。
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            各请求追踪头场景的接收、传播及拒绝证据列表。
        """
        records = []
        trace_id, request_id = secrets.token_hex(16), "trace-" + secrets.token_hex(8)
        for case, headers, expected_trace in (
            ("valid-traceparent", {"traceparent": "00-" + trace_id + "-" + secrets.token_hex(8) + "-01", "X-Request-Id": request_id}, trace_id),
            ("valid-compatibility-trace", {"X-Trace-Id": trace_id}, trace_id),
            ("missing", {}, None),
            ("invalid", {"traceparent": "not-a-trace", "X-Trace-Id": "invalid%0d%0aheader", "X-Request-Id": "invalid%0d%0aheader"}, None),
            ("all-zero", {"traceparent": "00-" + "0" * 32 + "-" + "0" * 16 + "-01", "X-Trace-Id": "0" * 32}, None),
        ):
            status, encoded, response_headers = self._exchange(port, "/api/v1/identity", headers=headers)
            response = json.loads(encoded)
            require(status == 200, "TRACE_CASE_REJECTED_VALID_IDENTITY_ROUTE")
            self._check_envelope(response)
            if expected_trace:
                require(response["traceId"] == expected_trace, "LEGAL_TRACE_WAS_NOT_CONTINUED")
            if case == "valid-traceparent":
                require(response["requestId"] == request_id, "LEGAL_REQUEST_ID_WAS_NOT_CONTINUED")
            require(response_headers.get("x-trace-id") == response["traceId"], "TRACE_RESPONSE_HEADER_MISMATCH")
            records.append({"role": role, "case": case, "status": status, "traceId": response["traceId"]})
        marker = "newline-" + secrets.token_hex(8)
        request = ("GET /api/v1/identity HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                   "X-Trace-Id: invalid\r\n\t" + marker + "\r\n"
                   "X-Request-Id: invalid\r\n\t" + marker + "\r\nConnection: close\r\n\r\n")
        with socket.create_connection(("127.0.0.1", port), timeout=4) as connection:
            connection.sendall(request.encode("ascii"))
            response = HTTPResponse(connection)
            response.begin()
            status, encoded = response.status, response.read()
            response.close()
        require(status in {200, 400}, "NEWLINE_TRACE_WAS_NOT_REJECTED_OR_REPLACED")
        if status == 200:
            self._check_envelope(json.loads(encoded))
            require(marker not in encoded.decode(), "NEWLINE_TRACE_VALUE_REFLECTED")
        require(marker not in self._log_text(role), "NEWLINE_TRACE_LOG_INJECTION")
        records.append({"role": role, "case": "wire-header-newline", "status": status, "rawValueLogged": False})
        return records

    def _health_snapshot(self, dependency=None):
        """按角色依赖集合核对存活、就绪和降级状态；未收敛时返回空值供轮询。

        Args:
            dependency: 预期发生故障的依赖名；None 表示预期所有依赖健康。

        Returns:
            全部角色均收敛到预期分级时的健康证据列表；尚未收敛时为 None。
        """
        records = []
        for name, role, port in INSTANCES:
            live_status, live = self._role_json(port, "/livez")
            ready_status, ready = self._role_json(port, "/readyz")
            self._check_envelope(live)
            self._check_envelope(ready)
            require(live_status == 200 and live["data"] == {"status": "UP"}, "DEPENDENCY_FAULT_KILLED_ROLE_LIVENESS")
            require(set(ready["data"]) == {"status"}, "PUBLIC_HEALTH_DETAIL_LEAK")
            self._no_credentials(json.dumps([live, ready]))
            diagnostic = self._diagnostic_at(port)
            require(set(diagnostic["dependencies"]) == PROBES[role], "ROLE_PROBES_BOUND_TO_UNRELATED_DEPENDENCIES")
            critical = dependency in CRITICAL[role]
            monitored = dependency in PROBES[role]
            expected_status = 503 if critical else 200
            expected_health = "DOWN" if critical else "DEGRADED" if monitored else "UP"
            if ready_status != expected_status or ready["data"]["status"] != expected_health:
                return None
            if monitored and diagnostic["dependencies"].get(dependency) != "DOWN":
                return None
            if any(value != "UP" for key, value in diagnostic["dependencies"].items() if key != dependency):
                return None
            records.append({"instance": name, "role": role, "critical": critical, "monitored": monitored,
                            "liveness": live_status, "readiness": ready_status, "status": ready["data"]["status"],
                            "dependencies": diagnostic["dependencies"]})
        return records

    def _all_roles_healthy(self):
        """判断全部角色是否已回到预期健康状态。

        Returns:
            全部角色健康状态已收敛到预期值时为 True。
        """
        return self._health_snapshot() is not None

    def health_faults(self):
        """仅隔离本次客户端代理或 AI 进程，验证各角色故障分级和有界恢复。

        Returns:
            各客户端依赖故障、恢复预算及管理接口访问边界的报告。
        """
        started = time.monotonic()
        self.wait_for(self._all_roles_healthy, 60)
        baseline = {name: self.processes[name][0].pid for name, _, _ in INSTANCES}
        checks = []
        for dependency in ("database", "redis", "broker", "registry", "objects", "metrics"):
            proxy = self.proxies[dependency]
            fault_started = time.monotonic()
            proxy.disconnect()
            if dependency == "registry":
                self.proxies["registry-grpc"].disconnect()
            try:
                self.wait_for(lambda: self._health_snapshot(dependency) is not None, 45)
                states = self._health_snapshot(dependency)
                require(states is not None, "ROLE_HEALTH_FAULT_STATE_NOT_STABLE")
                detected_seconds = round(time.monotonic() - fault_started, 3)
            finally:
                proxy.reconnect()
                if dependency == "registry":
                    self.proxies["registry-grpc"].reconnect()
            recovery_started = time.monotonic()
            self.wait_for(self._all_roles_healthy, 60)
            self._unchanged_running_roles(baseline)
            recovery_seconds = round(time.monotonic() - recovery_started, 3)
            require(recovery_seconds <= 60, "DEPENDENCY_HEALTH_RECOVERY_BUDGET_EXCEEDED")
            checks.append({"dependency": dependency, "roles": states, "faultDetectedSeconds": detected_seconds,
                           "recoverySeconds": recovery_seconds, "processPidsUnchanged": True})
        self.stop_process("ai-service")
        fault_started = time.monotonic()
        try:
            self.wait_for(lambda: self._health_snapshot("ai") is not None, 20)
            ai_states = self._health_snapshot("ai")
            require(ai_states is not None, "AI_DEGRADATION_STATE_NOT_STABLE")
            detected_seconds = round(time.monotonic() - fault_started, 3)
        finally:
            self.start_process("ai-service", [self.ai_python, "-m", "lisops_ai.runtime.server"])
        recovery_started = time.monotonic()
        self.wait_for(lambda: self.http("http://127.0.0.1:50052/readyz")[0] == 200 and self._all_roles_healthy(), 60)
        self._unchanged_running_roles(baseline)
        recovery_seconds = round(time.monotonic() - recovery_started, 3)
        require(recovery_seconds <= 60, "AI_HEALTH_RECOVERY_BUDGET_EXCEEDED")
        checks.append({"dependency": "ai", "roles": ai_states, "faultDetectedSeconds": detected_seconds,
                       "recoverySeconds": recovery_seconds, "processPidsUnchanged": True})
        access = self._management_path_checks()
        return self._role_report("health-fault-report.json", {"faults": checks, "managementPaths": access,
            "faultBoundary": "run-owned client proxies and run-owned AI process; shared data retained"}, started)

    def _unchanged_running_roles(self, expected):
        """核对指定角色 PID 仍存活且未更换，证明故障未中断无关角色。

        Args:
            expected: 仍应存活且 PID 不变的实例名称到 PID 映射。
        """
        for name, pid in expected.items():
            require(name in self.processes and self.processes[name][0].pid == pid
                    and self.processes[name][0].poll() is None, "UNRELATED_ROLE_PROCESS_STOPPED_OR_RESTARTED")

    def _management_path_checks(self):
        """验证编码及矩阵参数别名与原管理路径一致受鉴权保护。

        Returns:
            管理路径编码与矩阵参数别名仍受鉴权保护的证据列表。
        """
        paths = (
            ("/internal/diagnostics", "diagnostics"),
            ("/internal/diagnostics;probe", "diagnostics"),
            ("/internal/%64iagnostics", "diagnostics"),
            ("/%69nternal/diagnostics", "diagnostics"),
            ("/internal/actuator/prometheus", "metrics"),
            ("/internal/actuator;probe/prometheus", "metrics"),
            ("/internal/actuator/%70rometheus", "metrics"),
            ("/%69nternal/actuator/prometheus", "metrics"),
        )
        checks = []
        token = {"X-Lisops-Diagnostic-Token": self.runtime_environment["LISOPS_DIAGNOSTIC_TOKEN"]}
        for name, role, port in INSTANCES:
            self._identity_at(name, role, port)
            for path, kind in paths:
                authorized_status, encoded, _ = self._exchange(port, path, headers=token)
                require(authorized_status == 200, "MANAGEMENT_ALIAS_DID_NOT_REACH_PROTECTED_HANDLER")
                self._no_credentials(encoded.decode())
                if kind == "diagnostics":
                    response = json.loads(encoded)
                    self._check_envelope(response)
                    require(set(response["data"]) == {"dependencies", "registryCode"}, "AUTHORIZED_DIAGNOSTIC_DETAILS_UNBOUNDED")
                else:
                    require("lisops_http_requests_total{" in encoded.decode(), "AUTHORIZED_METRICS_ALIAS_NOT_EQUIVALENT")
                anonymous_status, anonymous, _ = self._exchange(port, path)
                require(anonymous_status in {401, 403}, "MANAGEMENT_ENCODING_OR_MATRIX_AUTH_BYPASS")
                self._check_envelope(json.loads(anonymous))
                checks.append({"instance": name, "path": path, "authorizedStatus": authorized_status,
                               "anonymousStatus": anonymous_status, "protectedHandlerProved": True})
            bad_status, _, _ = self._exchange(port, "/internal/diagnostics", headers={"Authorization": "Bearer synthetic-invalid-token"})
            require(bad_status in {401, 403}, "INVALID_DIAGNOSTIC_TOKEN_ACCEPTED")
        for port in (18082, 18085):
            for path in ("/internal/foundation/discovery", "/internal/foundation;probe/discovery",
                         "/internal/foundation/%64iscovery", "/%69nternal/foundation/discovery"):
                authorized_status, _, _ = self._exchange(port, path, {}, headers=token)
                anonymous_status, _, _ = self._exchange(port, path, {})
                require(authorized_status == 200 and anonymous_status in {401, 403}, "INTERNAL_FIXTURE_PATH_AUTH_BYPASS")
                checks.append({"instance": "control-plane" if port == 18082 else "control-plane-b", "path": path,
                               "authorizedStatus": authorized_status, "anonymousStatus": anonymous_status, "protectedHandlerProved": True})
        return checks

    def lifecycle(self):
        """执行独立角色停止、注销和重启恢复检查。

        Returns:
            逐实例独立停止、注销、重启和恢复的报告。
        """
        return self.roles_lifecycle()

    def roles_lifecycle(self):
        """逐个停止并重启角色实例，核对发现身份、日志和其余进程均保持正确。

        Returns:
            初始实例身份、独立重启和精确控制面身份恢复的报告。
        """
        started = time.monotonic()
        expected = self._expected_control_planes()
        self.wait_for(lambda: self._all_roles_healthy() and self._discovery_equals(expected), 60)
        initial = {name: self._identity_at(name, role, port) for name, role, port in INSTANCES}
        for name, role, _ in INSTANCES:
            self.wait_for(lambda name=name, role=role: self._startup_identity_logged(name, role), 5)
        records = []
        # 每个进程独立停止并恢复，两个控制面发现身份也分别验证。
        for name, role, port in (INSTANCES[4], *INSTANCES[:4]):
            case_started = time.monotonic()
            before_pids = {other: self.processes[other][0].pid for other, _, _ in INSTANCES}
            self.stop_process(name)
            self.wait_for(lambda: not self._port_open(port), 10)
            observer_port = 18085 if name == "control-plane" else 18082
            remaining = expected - {initial[name]["instanceId"]} if role == "control-plane" else expected
            self.wait_for(lambda: self._discovery_equals(remaining, observer_port), 60)
            after_stop = self._control_plane_instances(observer_port)
            survivors = {other: pid for other, pid in before_pids.items() if other != name}
            self._unchanged_running_roles(survivors)
            for other, other_role, other_port in INSTANCES:
                if other != name:
                    require(self.ready(other_port), "STOPPING_ONE_ROLE_INTERRUPTED_ANOTHER_ROLE")
                    self._identity_at(other, other_role, other_port)
            self.start_role(role, port, name)
            recovery_started = time.monotonic()
            self.wait_for(lambda: self.ready(port) and self._discovery_equals(expected), 60)
            self._unchanged_running_roles(survivors)
            self._identity_at(name, role, port)
            self.wait_for(lambda: self._startup_identity_logged(name, role), 5)
            require(self.processes[name][0].pid != before_pids[name], "ROLE_RESTART_DID_NOT_CREATE_NEW_PROCESS")
            recovery_seconds = round(time.monotonic() - recovery_started, 3)
            require(recovery_seconds <= 60, "ROLE_RESTART_RECOVERY_BUDGET_EXCEEDED")
            records.append({"stoppedInstance": name, "role": role, "instanceId": initial[name]["instanceId"],
                            "discoveredAfterStop": sorted(after_stop), "discoveredAfterRestart": sorted(self._control_plane_instances()),
                            "survivingPids": survivors, "restartedPid": self.processes[name][0].pid,
                            "survivingIdentitiesAndPidsUnchanged": True,
                            "startupLogIdentityMatches": True,
                            "restartReadySeconds": recovery_seconds,
                            "elapsedSeconds": round(time.monotonic() - case_started, 3)})
        self.wait_for(self._all_roles_healthy, 60)
        return self._role_report("roles-lifecycle-report.json",
            {"initialIdentities": initial, "independentStopRestartCases": records,
             "exactControlPlaneIdentitiesRestored": sorted(self._control_plane_instances())}, started)
