"""基于真实且限定范围的依赖构建并验证服务基础能力。"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

from foundation_support import ConnectionFaultProxy, ExistingInfrastructure, private_environment
from foundation_build_checks import BuildContractChecks
from foundation_clean_checks import CleanBuildChecks
from foundation_role_checks import RoleChecks
from foundation_adapter_checks import AdapterChecks
from foundation_observability_checks import ObservabilityChecks
from foundation_persistence_checks import PersistenceChecks
from foundation_resource_checks import ResourceChecks
from foundation_runtime_checks import RuntimeChecks
from foundation_security_fixtures import SecurityFixtures
from verify_infrastructure import ROOT, Runner, VerificationFailure, write_json

ROLES = {"api-gateway": 18081, "control-plane": 18082, "agent-gateway": 18083, "task-worker": 18084}


# 组织真实基础能力验收，可复用授权基础设施或创建专属隔离环境。
class FoundationRunner(RoleChecks, AdapterChecks, ObservabilityChecks, PersistenceChecks, ResourceChecks,
                       CleanBuildChecks, BuildContractChecks, RuntimeChecks, SecurityFixtures, Runner):
    # 登记随机数据库、角色、环境及自有资源集合，固定本次完整检查清单。
    def __init__(self, arguments):
        arguments.mode = "foundation"
        arguments.docker_context = arguments.docker_host = None
        super().__init__(arguments)
        self.runtime_environment = {}
        self.java_home = Path(arguments.java_home or os.environ.get("JAVA_HOME", ""))
        self.java = self.java_home / "bin" / ("java.exe" if os.name == "nt" else "java")
        self.processes = {}
        self.process_history = []
        self.proxies = {}
        self.created_databases = set()
        self.created_roles = set()
        self.additional_secrets = set()
        self.existing = ExistingInfrastructure.from_file(arguments.configuration_file) if arguments.configuration_file else None
        self.database_name = "lisops_g02_" + secrets.token_hex(5)
        self.migrator_name = "lisops_m_" + secrets.token_hex(5)
        self.runtime_name = "lisops_r_" + secrets.token_hex(5)
        self.fixture_environment = "g02" + secrets.token_hex(5)
        self.cleanup_complete = False
        self.source_snapshot = self.snapshot()
        self.expected = ["toolchain", "dependencies", "database.provision", "build.java", "build.python",
                         "build.web-go", "contracts", "runtime.start", "integration.junit", "persistence.runtime", "http.openapi",
                         "configuration.negatives", "registry.auth-grpc", "clients", "health.faults",
                         "observability", "roles.lifecycle", "release.routes", "ci.negatives", "cleanup", "secrets"]

    # 对依赖、应用环境和额外登记秘密统一脱敏。
    def sanitize(self, text):
        for name, credential in {**self.environment, **self.runtime_environment}.items():
            if credential and re.search("PASSWORD|PASS$|TOKEN|SECRET|ACCESS_KEY|IDENTITY_VALUE", name):
                text = text.replace(credential, "[REDACTED]")
        for credential in self.additional_secrets:
            text = text.replace(credential, "[REDACTED]")
        return text

    # 结合必需步骤、源码快照和清理状态写入完整验收结论。
    def save(self):
        absent = [step for step in self.expected if step not in {entry["stepId"] for entry in self.steps}]
        failed = sum(entry["status"] != "PASS" for entry in self.steps)
        current_snapshot = self.snapshot()
        unchanged = current_snapshot == self.source_snapshot
        write_json(self.report_dir / "gate-result.json", {
            "schemaVersion": 1, "gate": "G02", "runId": self.run_id,
            "status": "PASS" if not absent and not failed and unchanged else "FAIL", "requiredChecks": len(self.expected),
            "passedChecks": len(self.steps) - failed, "failedChecks": failed, "notRunChecks": absent,
            "elapsedSeconds": round(time.monotonic() - self.started, 3), "steps": self.steps,
            "buildSkipped": self.args.skip_build, "testResourcesRemoved": self.cleanup_complete,
            "infrastructureMode": "existing-user-authorized" if self.existing else "managed-isolated",
            "sharedVolumesRemoved": False, "snapshot": current_snapshot,
            "sourceSnapshotAtStart": self.source_snapshot, "sourceUnchangedDuringRun": unchanged})

    # 按路径及文件字节计算工作区快照，发现运行期间源码变化。
    @staticmethod
    def snapshot():
        paths = subprocess.check_output(["git", "ls-files", "--cached", "--others", "--exclude-standard", "-z"], cwd=ROOT)
        fingerprint = hashlib.sha256()
        for name in sorted(set(filter(None, paths.decode().split("\0")))):
            path = ROOT / name
            if path.is_file():
                fingerprint.update(name.encode() + b"\0" + path.read_bytes() + b"\0")
        return "workspace-sha256:" + fingerprint.hexdigest()

    # 按配置选择本次隔离项目或用户授权的既有 Compose 项目。
    def compose(self, *arguments, timeout=60):
        if not self.existing:
            return super().compose(*arguments, timeout=timeout)
        return self.docker("compose", "--project-directory", str(self.existing.directory),
                           "--project-name", self.existing.project, "--env-file", str(self.existing.environment_file),
                           "--file", str(self.existing.directory / "compose.yaml"), *arguments, timeout=timeout)

    # 核对锁定 JDK，并固定本次 Go 与 Python 的工具链环境。
    def toolchain(self):
        if not self.java.is_file():
            raise VerificationFailure("JDK21_HOME_REQUIRED")
        self.environment["JAVA_HOME"] = str(self.java_home)
        version = self.command([str(self.java), "-version"])
        if 'version "21.0.12.1"' not in version or "21.0.12.1+1" not in version:
            raise VerificationFailure("LOCKED_JDK21_VERSION_REQUIRED")
        self.environment["GOTOOLCHAIN"] = "local"
        self.environment["GOSUMDB"] = "sum.golang.org"
        self.environment["PYTHONUTF8"] = "1"
        return {"java": "21.0.12.1+1", "python": sys.version.split()[0], "toolchainAutoDownload": False}

    # 准备隔离构建状态与依赖，建立本次专用客户端故障代理。
    def attach_dependencies(self):
        self.workspace.mkdir(parents=True, exist_ok=False)
        self.prepare_clean_build()
        if self.existing:
            originals = private_environment(self.existing.environment_file)
            self.environment.update(originals)
            self.environment.update({"POSTGRES_DB": self.existing.admin_database,
                "RABBITMQ_DEFAULT_USER": self.existing.broker_username,
                "RABBITMQ_DEFAULT_PASS": originals.get("RABBITMQ_DEFAULT_PASS", originals.get("RABBITMQ_PASSWORD", "")),
                "RABBITMQ_DEFAULT_VHOST": self.existing.broker_vhost,
                "MINIO_ROOT_USER": self.existing.s3_access_key,
                "MINIO_ROOT_PASSWORD": originals.get("MINIO_ROOT_PASSWORD", originals.get("MINIO_PASSWORD", ""))})
            self.compose("start", "postgres", "redis", "rabbitmq", "nacos", "minio", "victoriametrics", timeout=120)
        else:
            self.prepare_managed_dependencies()
        self.wait_for(lambda: self.http("http://127.0.0.1:18848/nacos/v3/admin/core/state/readiness")[0] == 200, 120)
        self.initialize_nacos()
        versions = self.runtime_dependency_versions()
        if self.existing:
            self.infrastructure_before = self.infrastructure_signature()
        for dependency, target, listen in [("database", 15432, 25432), ("redis", 16379, 26379),
                ("broker", 15673, 25673), ("registry", 18848, 28848), ("registry-grpc", 19848, 29848),
                ("objects", 19000, 29000), ("metrics", 18428, 28428)]:
            proxy = ConnectionFaultProxy(target, listen)
            proxy.start()
            self.proxies[dependency] = proxy
        return {"services": 6, "freshApplicationDatabase": True, "originalVolumesRetained": True,
                "faultBoundary": "fixture client connections only", "existingConfigurationCopied": False,
                "runtimeVersions": versions}

    # 查询实际运行的依赖二进制与 pgvector 版本，并与锁定清单比较。
    def runtime_dependency_versions(self):
        lock = json.loads((ROOT / "deploy/local/images.lock.json").read_text(encoding="utf-8"))
        commands = {"postgres": ("postgres", "--version"), "redis": ("redis-server", "--version"),
                    "rabbitmq": ("rabbitmq-diagnostics", "-q", "server_version"),
                    "victoriametrics": ("/victoria-metrics-prod", "-version"),
                    "minio": ("/usr/local/bin/minio", "--version")}
        versions = {}
        for service, command in commands.items():
            actual = self.compose("exec", "--no-TTY", service, *command, timeout=30)
            expected = lock["services"][service]["version"]
            if expected not in actual:
                raise VerificationFailure("INFRASTRUCTURE_RUNTIME_VERSION_DRIFT")
            versions[service] = expected
        query = urllib.parse.urlencode({"accessToken": self.nacos_token})
        status, encoded = self.http("http://127.0.0.1:18848/nacos/v3/admin/core/state?" + query)
        state = json.loads(encoded).get("data", {})
        if status != 200 or state.get("version") != lock["services"]["nacos"]["version"]:
            raise VerificationFailure("NACOS_RUNTIME_VERSION_DRIFT")
        versions["nacos"] = state["version"]
        with self.database() as administration:
            version = administration.execute("SELECT default_version FROM pg_available_extensions WHERE name='vector'").fetchone()
        if version != (lock["services"]["postgres"]["pgvectorVersion"],):
            raise VerificationFailure("PGVECTOR_RUNTIME_VERSION_DRIFT")
        versions["pgvector"] = version[0]
        write_json(self.report_dir / "dependency-runtime-versions.json", {"status": "PASS", "runId": self.run_id, "versions": versions})
        return versions

    # 发送有界 JSON HTTP 请求，错误响应仍返回状态与正文供断言。
    @staticmethod
    def http(url, body=None, headers=None, method=None, timeout=4):
        encoded = json.dumps(body).encode() if body is not None else None
        request_headers = {"Content-Type": "application/json", **(headers or {})}
        request = urllib.request.Request(url, data=encoded, headers=request_headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as response:
            return response.code, response.read()

    # 以单调时钟轮询可恢复条件，超时后给出固定失败原因。
    @staticmethod
    def wait_for(predicate, timeout=60):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                if predicate() and time.monotonic() <= deadline:
                    return
            except (OSError, ValueError, KeyError):
                pass
            time.sleep(.25)
        raise VerificationFailure("CONDITION_DEADLINE_EXCEEDED")

    # 认证取得 Nacos 令牌；仅受管新环境允许首次初始化管理员。
    def initialize_nacos(self):
        password = self.environment["NACOS_ADMIN_PASSWORD"]
        for endpoint in ("/nacos/v1/auth/login", "/nacos/v3/auth/user/login"):
            body = urllib.parse.urlencode({"username": "nacos", "password": password}).encode()
            request = urllib.request.Request("http://127.0.0.1:18848" + endpoint, data=body)
            try:
                with urllib.request.urlopen(request, timeout=5) as response:
                    document = json.load(response)
                token = document.get("accessToken") or document.get("data", {}).get("accessToken")
                if token:
                    self.nacos_token = token
                    self.additional_secrets.add(token)
                    return
            except urllib.error.HTTPError as failure:
                if failure.code not in (401, 403, 404): raise VerificationFailure("NACOS_LOGIN_FAILED") from None
        # 既有环境认证失败直接退出，禁止借验收流程重置其管理员身份。
        if self.existing:
            raise VerificationFailure("EXISTING_NACOS_AUTHENTICATION_REJECTED")
        body = urllib.parse.urlencode({"password": password}).encode()
        request = urllib.request.Request("http://127.0.0.1:18848/nacos/v3/auth/user/admin", data=body)
        with urllib.request.urlopen(request, timeout=5): pass
        self.initialize_nacos()

    # 按用途选择管理员或运行账户，创建有连接超时的 PostgreSQL 连接。
    def database(self, database=None, *, runtime=False):
        import psycopg
        return psycopg.connect(host="127.0.0.1", port=15432,
            dbname=database or self.environment["POSTGRES_DB"],
            user=self.runtime_name if runtime else self.environment["POSTGRES_USER"],
            password=self.runtime_environment["LISOPS_DB_PASSWORD"] if runtime else self.environment["POSTGRES_PASSWORD"],
            connect_timeout=2, autocommit=True)

    # 为本次运行创建独立迁移、运行角色与专属数据库，并登记待清理资源。
    def provision_database(self):
        from psycopg import sql
        migration_password, runtime_password = secrets.token_hex(24), secrets.token_hex(24)
        self.runtime_environment.update({"LISOPS_DB_MIGRATION_PASSWORD": migration_password, "LISOPS_DB_PASSWORD": runtime_password})
        with self.database() as administration:
            for username, password in ((self.migrator_name, migration_password), (self.runtime_name, runtime_password)):
                administration.execute(sql.SQL("CREATE ROLE {} LOGIN PASSWORD {}").format(sql.Identifier(username), sql.Literal(password)))
                self.created_roles.add(username)
            administration.execute(sql.SQL("CREATE DATABASE {} OWNER {}").format(sql.Identifier(self.database_name), sql.Identifier(self.migrator_name)))
            self.created_databases.add(self.database_name)
        self.prepare_application_schema(self.database_name)
        self.application_environment()
        return {"separateMigrationAndRuntimeIdentities": True, "databaseCreated": True, "schema": "lisops"}

    # 创建应用 schema 和默认权限，保留迁移账户与业务运行账户的职责隔离。
    def prepare_application_schema(self, database_name):
        from psycopg import sql
        with self.database(database_name) as administration:
            administration.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
            administration.execute(sql.SQL("CREATE SCHEMA lisops AUTHORIZATION {}").format(sql.Identifier(self.migrator_name)))
            administration.execute(sql.SQL("GRANT USAGE ON SCHEMA lisops TO {}").format(sql.Identifier(self.runtime_name)))
            # 引导过程在就绪前写入 IAM 和审计行；V2 迁移另行收回审计表的修改及删除权限。
            administration.execute(sql.SQL("ALTER DEFAULT PRIVILEGES FOR ROLE {} IN SCHEMA lisops GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO {}")
                                   .format(sql.Identifier(self.migrator_name), sql.Identifier(self.runtime_name)))
            administration.execute(sql.SQL("ALTER DEFAULT PRIVILEGES FOR ROLE {} IN SCHEMA lisops GRANT USAGE,SELECT ON SEQUENCES TO {}")
                                   .format(sql.Identifier(self.migrator_name), sql.Identifier(self.runtime_name)))

    # 仅为当前验收器与子进程组合随机环境、代理端点和安全材料引用。
    def application_environment(self):
        self.runtime_environment.update({"JAVA_HOME": str(self.java_home), "SPRING_PROFILES_ACTIVE": "foundation-test",
            "LISOPS_ENVIRONMENT": self.fixture_environment, "LISOPS_HTTP_HOST": "127.0.0.1",
            "LISOPS_DB_URL": f"jdbc:postgresql://127.0.0.1:25432/{self.database_name}",
            "LISOPS_DB_USERNAME": self.runtime_name, "LISOPS_DB_MIGRATION_USERNAME": self.migrator_name,
            "LISOPS_DB_SCHEMA": "lisops", "LISOPS_NACOS_HOST": "127.0.0.1", "LISOPS_NACOS_PORT": "28848",
            "LISOPS_NACOS_USERNAME": "nacos", "LISOPS_NACOS_PASSWORD": self.environment["NACOS_ADMIN_PASSWORD"],
            "LISOPS_REDIS_HOST": "127.0.0.1", "LISOPS_REDIS_PORT": "26379", "LISOPS_REDIS_PASSWORD": self.environment["REDIS_PASSWORD"],
            "LISOPS_MQ_HOST": "127.0.0.1", "LISOPS_MQ_PORT": "25673", "LISOPS_MQ_USERNAME": self.environment["RABBITMQ_DEFAULT_USER"],
            "LISOPS_MQ_PASSWORD": self.environment["RABBITMQ_DEFAULT_PASS"], "LISOPS_MQ_VHOST": self.environment["RABBITMQ_DEFAULT_VHOST"],
            "LISOPS_S3_ENDPOINT": "http://127.0.0.1:29000", "LISOPS_S3_ACCESS_KEY": self.environment["MINIO_ROOT_USER"],
            "LISOPS_S3_SECRET_KEY": self.environment["MINIO_ROOT_PASSWORD"], "LISOPS_VM_ENDPOINT": "http://127.0.0.1:28428",
            "LISOPS_DIAGNOSTIC_TOKEN": secrets.token_hex(24), "LISOPS_AI_TARGET": "http://127.0.0.1:50051",
            "LISOPS_AI_DEADLINE": "500ms", "LISOPS_AI_PROFILE": "test", "LISOPS_AI_HOST": "127.0.0.1",
            "LISOPS_AI_PORT": "50051", "LISOPS_AI_RUNTIME_PORT": "50052", "PYTHONUTF8": "1",
            **self.security_environment()})
        self.environment.update(self.runtime_environment)

    # 通过隔离 Maven 执行入口运行指定目标，继承超时与预期退出码。
    def maven(self, goals, timeout=1200, expected=0):
        return self.clean_maven(goals, timeout=timeout, expected=expected)

    # 执行真实 Java 清理、构建及产物检查。
    def build_java(self):
        return self.build_java_clean()

    # 核对共享模块所有 class 文件均使用 JDK 21 字节码版本。
    @staticmethod
    def bytecode_major():
        classes = list((ROOT / "lisops-server/lisops-shared-contracts/target/classes").rglob("*.class"))
        if not classes or any(int.from_bytes(path.read_bytes()[6:8], "big") != 65 for path in classes):
            raise VerificationFailure("JAVA_BYTECODE_RELEASE_MISMATCH")
        return 65

    # 逐项运行完整检查；失败时清理已创建的自有资源，最终保存真实结果。
    def run(self):
        self.report_dir.mkdir(parents=True, exist_ok=False)
        actions = [self.toolchain, self.attach_dependencies, self.provision_database, self.build_java,
                   self.build_python, self.build_web_go, self.contracts, self.start_runtime, self.integration_junit, self.persistence_runtime,
                   self.http_openapi, self.configuration_negatives, self.registry_negatives, self.client_checks,
                   self.health_faults, self.observability, self.lifecycle, self.default_routes, self.ci_negatives,
                   self.cleanup, self.secret_scan_foundation]
        try:
            for step, action in zip(self.expected, actions, strict=True): self.step(step, action)
            if self.snapshot() != self.source_snapshot:
                raise VerificationFailure("SOURCE_CHANGED_DURING_VERIFICATION")
            return 0
        except VerificationFailure:
            if self.created_roles or self.process_history:
                try:
                    self.step("failure.cleanup", self.cleanup)
                except VerificationFailure:
                    self.stop_processes()
                    self.close_proxies()
            else:
                self.stop_processes()
                self.close_proxies()
            return 1
        finally:
            self.save()


# 复用构建检查能力，仅运行构建范围，不创建联调基础设施。
class FoundationBuildRunner(FoundationRunner):
    # 把必需检查限定为纯构建范围，保留与完整验收不同的结果文件。
    def __init__(self, arguments):
        super().__init__(arguments)
        self.expected = ["toolchain", "build.prepare", "build.java", "build.python", "build.web-go",
                         "contracts", "ci.build-negatives", "secrets"]

    # 创建本次工作目录并准备全新验收与 Maven 状态。
    def prepare_build_workspace(self):
        self.workspace.mkdir(parents=True, exist_ok=False)
        return self.prepare_clean_build()

    # 保存构建范围结果，明确完整联调未执行且未创建测试基础设施。
    def save(self):
        absent = [step for step in self.expected if step not in {entry["stepId"] for entry in self.steps}]
        failed = sum(entry["status"] != "PASS" for entry in self.steps)
        current_snapshot = self.snapshot()
        unchanged = current_snapshot == self.source_snapshot
        write_json(self.report_dir / "build-check-result.json", {
            "schemaVersion": 1, "scope": "BUILD_ONLY", "runId": self.run_id,
            "status": "PASS" if not absent and not failed and unchanged else "FAIL",
            "requiredChecks": len(self.expected), "passedChecks": len(self.steps) - failed,
            "failedChecks": failed, "notRunChecks": absent, "steps": self.steps,
            "elapsedSeconds": round(time.monotonic() - self.started, 3),
            "fullIntegration": "NOT_RUN", "fixtureInfrastructureCreated": False,
            "snapshot": current_snapshot, "sourceSnapshotAtStart": self.source_snapshot,
            "sourceUnchangedDuringRun": unchanged})

    # 按构建检查清单执行，拒绝运行期间源码变化并始终保存结果。
    def run(self):
        self.report_dir.mkdir(parents=True, exist_ok=False)
        actions = [self.toolchain, self.prepare_build_workspace, self.build_java, self.build_python,
                   self.build_web_go, self.contracts, self.ci_build_negatives, self.secret_scan_foundation]
        try:
            for step, action in zip(self.expected, actions, strict=True): self.step(step, action)
            if self.snapshot() != self.source_snapshot:
                raise VerificationFailure("SOURCE_CHANGED_DURING_VERIFICATION")
            return 0
        except VerificationFailure:
            return 1
        finally:
            self.save()


# 解析完整或构建模式，拒绝冲突参数后选择对应验收器。
def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report-directory", type=Path, required=True)
    parser.add_argument("--profile", choices=("full", "build"), default="full")
    parser.add_argument("--configuration-file", type=Path)
    parser.add_argument("--java-home")
    parser.add_argument("--maven-settings-file", type=Path)
    parser.add_argument("--skip-build", action="store_true", help="Debug only; cannot be accepted as a completed gate")
    arguments = parser.parse_args()
    if arguments.profile == "build" and (arguments.configuration_file or arguments.skip_build):
        parser.error("build profile does not accept --configuration-file or --skip-build")
    runner = {"full": FoundationRunner, "build": FoundationBuildRunner}[arguments.profile]
    return runner(arguments).run()


if __name__ == "__main__":
    sys.exit(main())
