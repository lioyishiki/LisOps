"""真实应用进程、协议效果与恢复断言。"""
from __future__ import annotations

import collections
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import signal
import shutil
import subprocess
import time
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

from verify_infrastructure import ROOT, VerificationFailure, write_json


def require(assertion, reason):
    """断言验收条件成立，否则抛出可公开记录的固定失败原因。

    Args:
        assertion: 本次验收断言是否成立。
        reason: 断言失败时写入公开报告的固定错误码，不应包含秘密或原始响应。

    Raises:
        VerificationFailure: 断言不成立，以传入的固定原因码终止当前检查。
    """
    if not assertion:
        raise VerificationFailure(reason)


class RuntimeChecks:
    """管理本次真实应用进程，并验证运行协议效果与基础能力可见性。"""

    def start_process(self, name, command, overrides=None):
        """以本次环境启动独立进程并登记所有权，收集覆盖项中的秘密用于日志脱敏。

        Args:
            name: 本次进程登记表中的角色实例名称。
            command: 用于启动本次自有子进程的命令参数列表。
            overrides: 只覆盖当前子进程的环境变量，同时登记其中的秘密值。

        Returns:
            已经登记进程、日志流与日志路径的 Popen 实例。
        """
        if name in self.processes:
            raise VerificationFailure("DUPLICATE_FIXTURE_PROCESS")
        environment = {**os.environ, **self.environment, **self.runtime_environment, **(overrides or {})}
        self.additional_secrets = getattr(self, "additional_secrets", set())
        for key, credential in (overrides or {}).items():
            if re.search("PASSWORD|PASS$|TOKEN|SECRET", key) and credential:
                self.additional_secrets.add(credential)
        generation = 1 + sum(entry["name"] == name for entry in self.process_history)
        log_path = self.workspace / (name + "-" + str(generation) + ".log")
        stream = log_path.open("wb")
        options = {"cwd": ROOT, "env": environment, "stdout": stream, "stderr": subprocess.STDOUT}
        if os.name == "nt": options["creationflags"] = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
        else: options["start_new_session"] = True
        process = subprocess.Popen([str(part) for part in command], **options)
        self.processes[name] = (process, stream, log_path)
        self.process_history.append({"name": name, "pid": process.pid, "path": log_path, "process": process})
        return process

    def stop_process(self, name):
        """有界停止指定自有进程，移除引导文件并保存脱敏后的日志。

        Args:
            name: 本次进程登记表中的角色实例名称。

        Returns:
            已停止进程的退出码。
        """
        process, stream, log_path = self.processes.pop(name)
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        stream.close()
        self.remove_bootstrap_fixture(name)
        text = self.sanitize(log_path.read_text(encoding="utf-8", errors="replace"))
        for credential in getattr(self, "additional_secrets", set()): text = text.replace(credential, "[REDACTED]")
        (self.report_dir / log_path.name).write_text(text, encoding="utf-8")
        return process.returncode

    def stop_processes(self):
        """停止登记表中的全部自有进程，避免触及其他应用实例。"""
        for name in tuple(self.processes): self.stop_process(name)

    def close_proxies(self):
        """关闭本次创建的故障代理并清空登记表。"""
        for proxy in self.proxies.values(): proxy.close()
        self.proxies.clear()

    def start_role(self, role, port, name=None, overrides=None):
        """从正式构建产物复制角色 JAR，以独立端口、身份和受保护引导文件启动。

        Args:
            role: 实例对应的 api-gateway、control-plane、agent-gateway 或 task-worker 角色名称。
            port: 本次角色实例的回环 HTTP 监听端口。
            name: 可选独立实例名称；未指定时使用角色名称。
            overrides: 只覆盖当前角色子进程的环境变量。

        Returns:
            已经登记所有权的角色进程 Popen 实例。
        """
        instance = name or role
        artifact = ROOT / f"lisops-server/lisops-{role}/target/lisops-{role}-0.1.0-SNAPSHOT.jar"
        require(artifact.is_file(), "ROLE_ARTIFACT_MISSING")
        artifact_copy = self.workspace / (instance + ".jar")
        shutil.copy2(artifact, artifact_copy)
        settings = {**self.security_role_environment(role, instance),
                    "LISOPS_HTTP_PORT": str(port), "LISOPS_INSTANCE_ID": self.fixture_environment + "-" + instance,
                    **(overrides or {})}
        return self.start_process(instance, [self.java, "-Xmx192m", "-XX:MaxDirectMemorySize=64m", "-jar", artifact_copy], settings)

    def ready(self, port):
        """查询指定回环端口的就绪状态。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            角色的就绪接口返回 HTTP 200 时为 True。
        """
        return self.http(f"http://127.0.0.1:{port}/readyz")[0] == 200

    def json_request(self, path, body=None, *, port=18082, headers=None, method=None):
        """发送本地 JSON 请求，并仅对内部测试路径附加诊断凭据。

        Args:
            path: 基础能力 HTTP API 的相对路径。
            body: 可选 JSON 请求体对象。
            port: 本次角色实例的回环 HTTP 监听端口。
            headers: 附加到当前 HTTP 请求的头字段；未指定时不附加额外字段。
            method: 当前 HTTP 请求使用的方法名称。

        Returns:
            整数 HTTP 状态码和已解析 JSON 响应二元组。
        """
        if path.startswith("/internal/foundation/"):
            headers = {"X-Lisops-Diagnostic-Token": self.runtime_environment["LISOPS_DIAGNOSTIC_TOKEN"], **(headers or {})}
        status, payload = self.http(f"http://127.0.0.1:{port}" + path, body, headers, method)
        return status, json.loads(payload)

    def start_runtime(self):
        """启动合成 AI 与四类 Java 角色，要求两个控制面实例可发现并就绪。

        Returns:
            本次启动的 Java 角色、AI 服务和合成诊断能力证据。
        """
        self.start_process("ai-service", [self.ai_python, "-m", "lisops_ai.runtime.server"])
        self.wait_for(lambda: self.http("http://127.0.0.1:50052/readyz")[0] == 200, 30)
        self.start_role("control-plane", 18082)
        self.wait_for(lambda: self.ready(18082), 120)
        for role, port in (("api-gateway", 18081), ("agent-gateway", 18083), ("task-worker", 18084), ("control-plane", 18085)):
            name = "control-plane-b" if port == 18085 else role
            self.start_role(role, port, name)
        for port in (18081, 18083, 18084, 18085): self.wait_for(lambda: self.ready(port), 120)
        self.wait_for(lambda: self.discovery_count() == 2, 60)
        return {"javaProcesses": 5, "roles": 4, "controlPlaneInstances": 2, "aiCapability": "SYNTHETIC_ONLY"}

    def integration_junit(self):
        """显式传入本次依赖信息执行集成测试，并拒绝失败或跳过的 JUnit 结果。

        Returns:
            真实执行的集成 JUnit 用例、通过数量和跳过数量证据。
        """
        self.environment.update({"LISOPS_TEST_AI_TARGET": self.runtime_environment["LISOPS_AI_TARGET"],
            "LISOPS_TEST_AI_RUNTIME": "http://127.0.0.1:50052",
            "LISOPS_TEST_DB_URL": f"jdbc:postgresql://127.0.0.1:15432/{self.database_name}",
            "LISOPS_TEST_DB_USERNAME": self.runtime_name,
            "LISOPS_TEST_DB_PASSWORD": self.runtime_environment["LISOPS_DB_PASSWORD"],
            "LISOPS_TEST_REDIS_HOST": "127.0.0.1", "LISOPS_TEST_REDIS_PORT": "16379",
            "LISOPS_TEST_REDIS_PASSWORD": self.runtime_environment["LISOPS_REDIS_PASSWORD"],
            "LISOPS_TEST_DB_MIGRATION_USERNAME": self.migrator_name,
            "LISOPS_TEST_DB_MIGRATION_PASSWORD": self.runtime_environment["LISOPS_DB_MIGRATION_PASSWORD"]})
        self.integration_started_epoch = time.time()
        self.maven("-Pintegration verify", timeout=600)
        reports = list((ROOT / "lisops-server").rglob("target/failsafe-reports/TEST-*.xml"))
        require(bool(reports), "REAL_INTEGRATION_REPORTS_MISSING")
        cases = []
        for path in reports:
            suite = ET.parse(path).getroot()
            require(int(suite.attrib.get("errors", 0)) == int(suite.attrib.get("failures", 0)) == int(suite.attrib.get("skipped", 0)) == 0,
                    "INTEGRATION_TEST_FAILED_OR_SKIPPED")
            cases.extend({"class": testcase.get("classname"), "name": testcase.get("name"), "seconds": testcase.get("time")}
                         for testcase in suite.findall("testcase"))
        report = {"status": "PASS", "cases": cases, "passedTests": len(cases), "skippedTests": 0}
        write_json(self.report_dir / "integration-junit.json", report)
        return report


    def discovery_count(self):
        """读取内部发现结果，供等待两个控制面实例就绪使用。

        Returns:
            精确环境中的控制面发现实例数量。
        """
        status, response = self.json_request("/internal/foundation/discovery", {})
        require(status == 200, "DISCOVERY_HTTP_FAILED")
        return len(response["data"]["instances"])




    def event_count(self, event_id):
        """查询本次数据库中指定事件的落库条数，验证消息幂等。

        Args:
            event_id: 需要统计数据库业务记录的事件标识。

        Returns:
            当前隔离数据库中该事件标识的业务记录数量。
        """
        with self.database(self.database_name) as connection:
            return connection.execute("SELECT count(*) FROM lisops.foundation_events WHERE event_id=%s", (event_id,)).fetchone()[0]

    def dead_message_count(self):
        """被动读取本次环境死信队列的消息数，不创建新队列。

        Returns:
            当前隔离死信队列中的消息数量。
        """
        import pika
        parameters = pika.ConnectionParameters("127.0.0.1", 15673, self.environment["RABBITMQ_DEFAULT_VHOST"],
            pika.PlainCredentials(self.environment["RABBITMQ_DEFAULT_USER"], self.environment["RABBITMQ_DEFAULT_PASS"]), socket_timeout=2)
        with pika.BlockingConnection(parameters) as connection:
            return connection.channel().queue_declare("lisops." + self.fixture_environment + ".foundation.dead", passive=True).method.message_count

    def _metric_value(self):
        """按本次环境查询合成指标值，尚未可见时返回空值。

        Returns:
            第一条匹配时间序列的浮点读数；没有匹配结果时为 None。
        """
        expression = 'lisops_foundation_fixture{environment="' + self.fixture_environment + '"}'
        _, response = self.http("http://127.0.0.1:18428/api/v1/query?nocache=1&query=" + urllib.parse.quote(expression))
        samples = json.loads(response)["data"]["result"]
        return float(samples[0]["value"][1]) if samples else None




    def prometheus(self, port):
        """使用诊断身份读取 Java 指标端点，拒绝未成功导出的结果。

        Args:
            port: 本次角色实例的回环 HTTP 监听端口。

        Returns:
            已授权读取的 Prometheus 原始指标文本。
        """
        status, body = self.http(f"http://127.0.0.1:{port}/internal/actuator/prometheus",
            headers={"Authorization": "Bearer " + self.runtime_environment["LISOPS_DIAGNOSTIC_TOKEN"]})
        require(status == 200, "AUTHORIZED_METRIC_EXPORT_FAILED")
        return body.decode()



    def default_routes(self):
        """以默认本地模式启动独立网关，验证基础测试与未来能力路径未默认暴露。

        Returns:
            五条仅测试 API 在默认生产配置下均不可访问的证据。
        """
        self.start_role("agent-gateway", 18086, "default-profile", {"SPRING_PROFILES_ACTIVE": "local"})
        try:
            self.wait_for(lambda: self.ready(18086), 60)
            for path in ("/foundation/http/failure", "/foundation/ai/diagnose", "/api/v1/login", "/api/v1/tasks", "/agent/connect"):
                status, _ = self.json_request(path, {}, port=18086)
                require(status == 404, "UNIMPLEMENTED_OR_TEST_ROUTE_EXPOSED_BY_DEFAULT")
        finally: self.stop_process("default-profile")
        return {"testAndFutureRoutesReturned404": 5, "businessCapabilitiesClaimed": False}


    def secret_scan_foundation(self):
        """检查本次报告中是否含已知环境秘密，仅报告文件名和命中数量。

        Returns:
            本次公开报告与日志的扫描文件数及零秘密匹配证据。
        """
        credentials = {credential for name, credential in self.environment.items()
                       if credential and re.search("PASSWORD|PASS$|TOKEN|SECRET|ACCESS_KEY|IDENTITY_VALUE", name)}
        credentials.update(getattr(self, "additional_secrets", set()))
        files = [path for path in self.report_dir.rglob("*") if path.is_file()]
        findings = []
        for path in files:
            text = path.read_text(encoding="utf-8", errors="replace")
            if any(credential in text for credential in credentials): findings.append(path.name)
        report = {"status": "PASS" if not findings else "FAIL", "filesScanned": len(files),
                  "credentialMatches": len(findings), "findingPaths": findings, "credentialValuesPrinted": False}
        write_json(self.report_dir / "secret-scan-summary.json", report)
        require(not findings, "RUNTIME_REPORT_CREDENTIAL_LEAK")
        return report
