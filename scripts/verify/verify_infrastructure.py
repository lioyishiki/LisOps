#!/usr/bin/env python3
"""构建并验证隔离的 LisOps 基础设施环境。"""

from __future__ import annotations

import argparse
import datetime as dt
import importlib.metadata
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import time
import urllib.parse


ROOT = Path(__file__).resolve().parents[2]
LOCAL = ROOT / "deploy" / "local"
SERVICES = ("postgres", "redis", "rabbitmq", "nacos", "victoriametrics", "minio")
PROTECTED_PROJECTS = ("lisops-local", "unrelated-project")


class VerificationFailure(Exception):
    """可安全写入公开报告的固定、无敏感内容的失败原因。"""


# 先写同目录临时文件再替换报告，避免读取方看到部分 JSON。
def write_json(path: Path, value: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    temporary.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(path)


# 核对已安装基础设施验收依赖的锁定版本，缺少或漂移时立即失败。
def check_dependencies() -> None:
    content = (ROOT / "scripts" / "verify" / "requirements-infrastructure.txt").read_text(encoding="utf-8")
    for package, expected in re.findall(r"^([A-Za-z0-9_-]+)==([^\s\\;]+)", content, re.MULTILINE):
        if package == "tzdata" and sys.platform != "win32":
            continue
        try:
            actual = importlib.metadata.version(package)
        except importlib.metadata.PackageNotFoundError:
            raise VerificationFailure("PINNED_DEPENDENCIES_MISSING") from None
        if actual != expected:
            raise VerificationFailure("PINNED_DEPENDENCY_VERSION_MISMATCH")


# 管理单次隔离基础设施运行、命令证据、归属检查与报告。
class Runner:
    # 创建带日期和随机后缀的运行身份，并初始化资源与清理证据登记。
    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.run_id = dt.datetime.now(dt.timezone(dt.timedelta(hours=8))).strftime("%Y%m%d") + secrets.token_hex(6)
        self.project = "lisops-verify-" + self.run_id
        self.image = "lisops/minio:verify-" + self.run_id
        self.workspace = ROOT / ".build" / self.run_id
        self.env_file = self.workspace / ".env"
        self.build_root = self.workspace / "minio-build"
        self.report_dir = args.report_directory.resolve()
        self.steps: list[dict] = []
        self.expected: list[str] = []
        self.environment: dict[str, str] = {}
        self.started = time.monotonic()
        self.pwsh = shutil.which("pwsh")
        self.docker_executable = shutil.which("docker")
        self.current_step = "initialization"
        self.fixture_reports: list[str] = []
        self.owned_volumes: list[str] = []
        self.protected_before: dict = {}
        self.reset_completed = False
        self.cleanup_verified = False
        self.sequence = 0

    # 在保存输出前替换已知环境秘密，优先处理较长值避免部分匹配残留。
    def sanitize(self, text: str) -> str:
        for key, value in sorted(self.environment.items(), key=lambda pair: len(pair[1]), reverse=True):
            if value and re.search(r"PASSWORD|PASS$|TOKEN|IDENTITY_VALUE", key):
                text = text.replace(value, "[REDACTED]")
        return text

    # 有界执行子命令，超时终止自有进程树，并只保存脱敏输出和固定失败原因。
    def command(self, arguments: list[str], *, timeout: float = 60, expected: int = 0) -> str:
        self.sequence += 1
        log_name = f"{self.sequence:03d}-{self.current_step}.log"
        options = {"cwd": str(ROOT), "stdout": subprocess.PIPE, "stderr": subprocess.STDOUT,
                   "text": True, "encoding": "utf-8", "errors": "replace"}
        if self.environment:
            options["env"] = {**os.environ, **self.environment}
        if os.name == "nt":
            options["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_NO_WINDOW
        else:
            options["start_new_session"] = True
        try:
            with subprocess.Popen(arguments, **options) as process:
                try:
                    output, _ = process.communicate(timeout=max(.1, timeout))
                except subprocess.TimeoutExpired:
                    if os.name == "nt":
                        subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"],
                                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
                    else:
                        os.killpg(process.pid, signal.SIGKILL)
                    output, _ = process.communicate()
                    (self.report_dir / log_name).write_text(self.sanitize(output), encoding="utf-8")
                    raise VerificationFailure("COMMAND_DEADLINE_EXCEEDED")
                (self.report_dir / log_name).write_text(self.sanitize(output), encoding="utf-8")
                if process.returncode != expected:
                    raise VerificationFailure("CHILD_COMMAND_FAILED" if expected == 0 else "NEGATIVE_CASE_NOT_REJECTED")
                return self.sanitize(output.strip())
        except OSError:
            raise VerificationFailure("REQUIRED_EXECUTABLE_UNAVAILABLE") from None

    # 按显式 context 或 host 调用 Docker，避免隐式切换其他守护进程。
    def docker(self, *arguments: str, timeout: float = 60) -> str:
        target = []
        if self.args.docker_context:
            target = ["--context", self.args.docker_context]
        if self.args.docker_host:
            target = ["--host", self.args.docker_host]
        return self.command([self.docker_executable or "docker", *target, *arguments], timeout=timeout)

    # 将显式 Docker 目标转换为本地 PowerShell 脚本参数。
    def target_arguments(self) -> list[str]:
        if self.args.docker_context:
            return ["-DockerContext", self.args.docker_context]
        if self.args.docker_host:
            return ["-DockerHost", self.args.docker_host]
        return []

    # 给仓库脚本传入本次环境文件、项目和 Docker 目标，统一超时与预期退出码。
    def script(self, name: str, *arguments: str, timeout: float = 60, expected: int = 0,
               project: str | None = None, with_project: bool = True) -> str:
        command = [self.pwsh or "pwsh", "-NoProfile", "-File", str(LOCAL / name), "-EnvFile", str(self.env_file)]
        if with_project:
            command += ["-ProjectName", project or self.project]
        if name not in ("init-local.ps1",):
            command += self.target_arguments()
        return self.command([*command, *arguments], timeout=timeout, expected=expected)

    # 使用本次专属项目名和环境文件执行 Compose 操作。
    def compose(self, *arguments: str, timeout: float = 60) -> str:
        return self.docker("compose", "--project-name", self.project, "--env-file", str(self.env_file),
                           "--file", str(LOCAL / "compose.yaml"), *arguments, timeout=timeout)

    # 记录单项实际结果与耗时，失败时转换为公开原因并立即保存报告。
    def step(self, step_id: str, action) -> None:
        self.current_step = step_id
        started = time.monotonic()
        record = {"stepId": step_id, "status": "FAIL", "elapsedSeconds": 0, "reason": None}
        try:
            details = action()
            record["status"] = "PASS"
            if details is not None:
                record["details"] = details
        except VerificationFailure as error:
            record["reason"] = str(error)
            raise
        except Exception:
            record["reason"] = "VERIFICATION_OPERATION_FAILED"
            raise VerificationFailure("VERIFICATION_OPERATION_FAILED") from None
        finally:
            record["elapsedSeconds"] = round(time.monotonic() - started, 3)
            self.steps.append(record)
            self.save()

    # 汇总必需步骤与清理标记，未执行或失败的步骤不能形成通过结论。
    def save(self) -> None:
        executed = {step["stepId"] for step in self.steps}
        missing = [name for name in self.expected if name not in executed]
        failed = sum(step["status"] != "PASS" for step in self.steps)
        complete = not missing and not failed
        write_json(self.report_dir / "gate-result.json", {
            "schemaVersion": 1, "runId": self.run_id, "project": self.project,
            "mode": self.args.mode, "status": "PASS" if complete else "FAIL",
            "elapsedSeconds": round(time.monotonic() - self.started, 3),
            "requiredChecks": len(self.expected), "passedChecks": len(self.steps) - failed,
            "failedChecks": failed, "notRunChecks": missing, "steps": self.steps,
            "protocolReports": self.fixture_reports, "environmentFile": str(self.env_file),
            "image": self.image, "buildRoot": str(self.build_root),
            "isolatedResourcesRemoved": self.cleanup_verified,
            "failurePolicy": "preserve_isolated_resources_for_diagnosis",
            "keepOnFailureRequested": self.args.keep_on_failure,
            "minioImageCleanupPolicy": "retain_if_created",
            "victoriaMetricsFixturePolicy": "unique_run_label; isolated_volume_removed_on_success",
        })

    # 校验仓库虚拟环境、锁定依赖和 Docker Linux/amd64 平台。
    def tooling(self) -> dict:
        if Path(sys.prefix).resolve() != (ROOT / ".venv").resolve() or sys.version_info[:2] != (3, 12):
            raise VerificationFailure("REPOSITORY_PYTHON_VENV_REQUIRED")
        check_dependencies()
        if not self.pwsh or not self.docker_executable:
            raise VerificationFailure("REQUIRED_EXECUTABLE_UNAVAILABLE")
        actual = json.loads(self.docker("info", "--format", "{{json .}}"))
        if actual.get("OSType") != "linux" or actual.get("Architecture") not in ("x86_64", "amd64"):
            raise VerificationFailure("DOCKER_PLATFORM_MISMATCH")
        return {"dockerVersion": actual.get("ServerVersion"), "platform": "linux/amd64"}

    # 按精确 Compose 项目标签盘点容器与卷，记录资源及运行状态。
    def resource_names(self, project: str) -> dict:
        containers = self.docker("container", "ls", "--all", "--filter", f"label=com.docker.compose.project={project}",
                                 "--format", "{{.ID}}|{{.State}}").splitlines()
        volumes = self.docker("volume", "ls", "--filter", f"label=com.docker.compose.project={project}",
                              "--format", "{{.Name}}").splitlines()
        return {"containers": sorted(containers), "volumes": sorted(volumes)}

    # 记录不属于本次项目的容器和卷，供清理后对比保护。
    def unrelated_resources(self) -> dict:
        containers = self.docker("container", "ls", "--all", "--format",
                                 '{{.ID}}|{{.State}}|{{.Label "com.docker.compose.project"}}').splitlines()
        volumes = self.docker("volume", "ls", "--format",
                              '{{.Name}}|{{.Label "com.docker.compose.project"}}').splitlines()
        return {"containers": sorted(item for item in containers if item.rsplit("|", 1)[-1] != self.project),
                "volumes": sorted(item for item in volumes if item.rsplit("|", 1)[-1] != self.project)}

    # 确认本次项目资源、镜像与构建目录均不存在，再记录其他资源基线。
    def empty_environment(self) -> dict:
        resources = self.resource_names(self.project)
        named = self.docker("volume", "ls", "--filter", f"name=^{self.project}_", "--format", "{{.Name}}")
        image = self.docker("image", "ls", "--filter", f"reference={self.image}", "--format", "{{.ID}}")
        if resources["containers"] or resources["volumes"] or named or image or self.build_root.exists():
            raise VerificationFailure("ENVIRONMENT_NOT_EMPTY")
        self.protected_before = self.unrelated_resources()
        return {"projectContainers": 0, "projectVolumes": 0, "targetImageExists": False,
                "buildDirectoryExists": False, "sourceCacheReused": False}

    # 为本次运行生成私有环境文件，并只在内存加载其凭据。
    def initialize(self) -> dict:
        self.script("init-local.ps1", "-Quiet", with_project=False)
        for line in self.env_file.read_text(encoding="utf-8-sig").splitlines():
            if line and not line.startswith("#"):
                key, _, value = line.partition("=")
                self.environment[key] = value
        return {"credentialsPrinted": False, "isolatedFile": True}

    # 核对 Compose 声明卷名称与本次实际卷名，确认没有复用已有卷。
    def declared_volumes_absent(self) -> dict:
        names = self.compose("config", "--volumes").splitlines()
        if not names or any(not re.fullmatch(r"[a-z0-9][a-z0-9-]*", name) for name in names):
            raise VerificationFailure("DECLARED_VOLUME_SET_INVALID")
        self.owned_volumes = [self.project + "_" + name for name in sorted(names)]
        current = set(self.docker("volume", "ls", "--format", "{{.Name}}").splitlines())
        if current.intersection(self.owned_volumes):
            raise VerificationFailure("DECLARED_VOLUME_ALREADY_EXISTS")
        return {"volumes": self.owned_volumes, "existingCount": 0}

    # 冷构建本次 MinIO 镜像，核对来源、运行用户、耗时和临时源码清理证明。
    def cold_build(self) -> dict:
        command = [self.pwsh, "-NoProfile", "-File", str(LOCAL / "build-minio.ps1"),
                   "-Image", self.image, "-BuildRoot", str(self.build_root),
                   "-GoProxy", self.args.go_proxy, "-BuildInfoPath", str(self.report_dir / "minio-build-info.json"),
                   "-DependencyManifestPath", str(self.report_dir / "minio-dependencies.json"),
                   "-TimeoutSeconds", "1800", *self.target_arguments()]
        self.command(command, timeout=1800)
        info = json.loads((self.report_dir / "minio-build-info.json").read_text(encoding="utf-8-sig"))
        image_id = self.docker("image", "inspect", "--format", "{{.Id}}", self.image)
        if (not re.fullmatch(r"sha256:[a-f0-9]{64}", image_id) or info.get("verifiedImageId") != image_id
                or info.get("status") != "verified" or info.get("runtimeUidGid") != "10001:10001"
                or info.get("sourceCommit") != "9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a"
                or info.get("release") != "RELEASE.2025-10-15T17-29-55Z"
                or not info.get("temporarySourceAndCachesRemoved") or self.build_root.exists()
                or info.get("elapsedSeconds", 1801) > 1800):
            raise VerificationFailure("BUILT_IMAGE_ATTESTATION_INVALID")
        return {"imageId": image_id, "buildInfo": "minio-build-info.json", "sourceAndCacheRemoved": True}

    # 只更新本次隔离环境文件里的 MinIO 镜像引用，不改共享配置。
    def select_built_image(self) -> dict:
        lines = self.env_file.read_text(encoding="utf-8-sig").splitlines()
        if sum(line.startswith("MINIO_IMAGE=") for line in lines) != 1:
            raise VerificationFailure("MINIO_IMAGE_ASSIGNMENT_INVALID")
        lines = ["MINIO_IMAGE=" + self.image if line.startswith("MINIO_IMAGE=") else line for line in lines]
        self.env_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
        self.environment["MINIO_IMAGE"] = self.image
        return {"image": self.image, "onlyIsolatedEnvironmentModified": True}

    # 验证六项服务诊断与回环端口契约，故障场景必须只识别预期服务。
    def diagnosis(self, *, ready: bool = True, failed_service: str | None = None, timeout: float = 30) -> dict:
        output = self.script("diagnose-local.ps1", expected=0 if ready else 1, timeout=timeout)
        report = json.loads(output)
        services = report.get("services", [])
        if len(services) != 6 or {item["service"] for item in services} != set(SERVICES):
            raise VerificationFailure("DIAGNOSTIC_SERVICE_SET_MISMATCH")
        failed = sorted(item["service"] for item in services if not item["ready"])
        if ready and (report.get("status") != "READY" or failed):
            raise VerificationFailure("SIX_SERVICES_NOT_READY")
        if not ready and (report.get("status") != "DEGRADED" or failed != [failed_service]):
            raise VerificationFailure("FAULT_NOT_IDENTIFIED_EXACTLY")
        if ready:
            bindings = [port for item in services for port in item.get("ports", [])]
            if len(bindings) != 10 or any(not port["bindingVerified"] or not port["reachable"] for port in bindings):
                raise VerificationFailure("LOOPBACK_PORT_CONTRACT_MISMATCH")
        return {"status": report["status"], "unavailableServices": failed, "serviceCount": len(services)}

    # 核对运行容器的镜像内容、锁定引用、实际版本及端口就绪。
    def identities_and_bindings(self) -> dict:
        readiness = self.diagnosis()
        lock = json.loads((LOCAL / "images.lock.json").read_text(encoding="utf-8"))
        images = []
        for service in SERVICES:
            reference = self.image if service == "minio" else lock["services"][service]["reference"]
            container = self.compose("ps", "--quiet", service)
            actual = self.docker("container", "inspect", "--format", "{{.Config.Image}}|{{.Image}}", container)
            configured, separator, image_id = actual.partition("|")
            locked_id = self.docker("image", "inspect", "--format", "{{.Id}}", reference)
            if not separator or configured != reference or image_id != locked_id:
                raise VerificationFailure("RUNNING_IMAGE_LOCK_MISMATCH")
            images.append({"service": service, "lockedReference": reference, "runningImageId": image_id,
                           "referenceAndContentVerified": True})
        version_commands = {
            "postgres": ("postgres", "--version"),
            "redis": ("redis-server", "--version"),
            "rabbitmq": ("rabbitmq-diagnostics", "-q", "server_version"),
            "victoriametrics": ("/victoria-metrics-prod", "-version"),
            "minio": ("/usr/local/bin/minio", "--version"),
        }
        versions = []
        for service, command in version_commands.items():
            output = self.compose("exec", "--no-TTY", service, *command, timeout=30)
            expected = lock["services"][service]["version"]
            if expected not in output:
                raise VerificationFailure("RUNNING_BINARY_VERSION_MISMATCH")
            versions.append({"service": service, "version": expected, "source": "running_binary"})
        versions.append({"service": "nacos", "version": lock["services"]["nacos"]["version"],
                         "source": "diagnostic_http_state"})
        write_json(self.report_dir / "images-and-versions.json", {"images": images, "versions": versions})
        return {**readiness, "lockedRuntimeImages": len(images), "actualVersions": len(versions),
                "report": "images-and-versions.json"}

    # 在容器网络内检查固定服务 DNS 与端口连通性。
    def internal_network(self) -> dict:
        ports = {"postgres": (5432,), "redis": (6379,), "rabbitmq": (5672, 15672),
                 "nacos": (8080, 8848, 9848), "victoriametrics": (8428,), "minio": (9000, 9001)}
        results = []
        for service, service_ports in ports.items():
            resolution = self.compose("exec", "--no-TTY", "postgres", "timeout", "5", "getent", "hosts", service, timeout=10)
            if not resolution:
                raise VerificationFailure("INTERNAL_SERVICE_DNS_FAILED")
            for port in service_ports:
                # 此 shell 片段只接受仓库固定的服务名和端口，不拼接外部输入。
                command = f"exec 3<>/dev/tcp/{service}/{port}; exec 3>&-; exec 3<&-"
                self.compose("exec", "--no-TTY", "postgres", "timeout", "5", "bash", "-ec", command, timeout=10)
            results.append({"service": service, "dnsResolvedInsideContainer": True,
                            "reachableInternalPorts": list(service_ports), "probeContainer": "postgres"})
        return {"services": results, "checkedPorts": sum(len(value) for value in ports.values())}

    # 执行本次六服务启动，核对就绪数量与整体启动时限。
    def start(self) -> dict:
        output = self.script("start-local.ps1", "-TimeoutSeconds", "300", timeout=305)
        report = json.loads(output)
        if report.get("status") != "READY" or report.get("readyServices") != 6 or report.get("elapsedSeconds", 301) > 300:
            raise VerificationFailure("START_READINESS_CONTRACT_FAILED")
        return report

    # 运行真实协议检查并核对报告的六服务覆盖及全部结果。
    def fixture(self, name: str, mode: str) -> dict:
        report_path = self.report_dir / f"service-checks-{name}.json"
        if report_path.name not in self.fixture_reports:
            self.fixture_reports.append(report_path.name)
        output = self.command([sys.executable, str(ROOT / "tests" / "integration" / "infrastructure" / "check_services.py"),
                               "--env-file", str(self.env_file), "--project", self.project,
                               "--run-id", self.run_id + "-" + name, "--report", str(report_path), "--mode", mode], timeout=240)
        result = json.loads(output)
        document = json.loads(report_path.read_text(encoding="utf-8"))
        invocation = document["invocations"][-1]
        checks = invocation["checks"]
        if not result.get("passed") or not invocation.get("passed") or not checks or any(not item["passed"] for item in checks):
            raise VerificationFailure("SERVICE_PROTOCOL_CHECK_FAILED")
        if {item["service"] for item in checks} != set(SERVICES):
            raise VerificationFailure("SERVICE_PROTOCOL_COVERAGE_INCOMPLETE")
        return {"report": report_path.name, "mode": mode, "checks": len(checks), "services": 6}

    # 在统一一百二十秒预算内恢复单项服务并重新诊断。
    def recover_service(self, service: str) -> dict:
        started = time.monotonic()
        self.compose("up", "--detach", "--wait", "--wait-timeout", "120", service, timeout=120)
        remaining = 120 - (time.monotonic() - started)
        if remaining <= 0:
            raise VerificationFailure("SERVICE_RECOVERY_DEADLINE_EXCEEDED")
        # 诊断子进程有自身的有限 I/O 超时，外层仍校验统一恢复截止时间。
        details = self.diagnosis(timeout=remaining)
        elapsed = time.monotonic() - started
        if elapsed > 120:
            raise VerificationFailure("SERVICE_RECOVERY_DEADLINE_EXCEEDED")
        return {**details, "service": service, "elapsedSeconds": round(elapsed, 3)}

    # 验证清理脚本拒绝受保护项目，禁止删除其资源。
    def reject_protected_cleanup(self) -> dict:
        for project in PROTECTED_PROJECTS:
            output = self.script("reset-local.ps1", project=project, expected=1)
            result = json.loads(output)
            if result.get("reason") != "ISOLATED_PROJECT_REQUIRED":
                raise VerificationFailure("PROTECTED_PROJECT_CLEANUP_NOT_REFUSED")
        return {"rejectedProjects": list(PROTECTED_PROJECTS), "resourcesDeleted": False}

    # 在删除前逐项核验容器与卷的 Compose 项目、服务和逻辑卷归属。
    def ownership(self) -> dict:
        containers = self.docker("container", "ls", "--all", "--filter", f"label=com.docker.compose.project={self.project}",
                                 "--format", "{{.ID}}").splitlines()
        if len(containers) != 6:
            raise VerificationFailure("PROJECT_CONTAINER_COUNT_MISMATCH")
        seen_services = []
        container_evidence = []
        volume_evidence = []
        for container in containers:
            identity = self.docker("container", "inspect", "--format",
                                   '{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.service"}}', container)
            project, separator, service = identity.partition("|")
            if not separator or project != self.project or service not in SERVICES:
                raise VerificationFailure("CONTAINER_OWNERSHIP_MISMATCH")
            seen_services.append(service)
            container_evidence.append({"id": container, "composeProject": project, "composeService": service})
        if set(seen_services) != set(SERVICES):
            raise VerificationFailure("PROJECT_SERVICE_SET_MISMATCH")
        # 卷的物理名称与 Compose 项目及逻辑名必须完全对应，不能只凭名称前缀认定归属。
        for volume in self.owned_volumes:
            identity = self.docker("volume", "inspect", "--format",
                                   '{{index .Labels "com.docker.compose.project"}}|{{index .Labels "com.docker.compose.volume"}}', volume)
            project, separator, logical_name = identity.partition("|")
            if not separator or project != self.project or volume != project + "_" + logical_name:
                raise VerificationFailure("VOLUME_OWNERSHIP_MISMATCH")
            volume_evidence.append({"name": volume, "composeProject": project, "composeVolume": logical_name})
        return {"containerProjectLabelsVerified": 6, "volumeProjectLabelsVerified": len(self.owned_volumes),
                "project": self.project, "containers": container_evidence, "volumes": volume_evidence}

    # 调用经过归属检查的隔离重置入口，并记录实际完成状态。
    def reset(self) -> dict:
        output = self.script("reset-local.ps1", timeout=120)
        report = json.loads(output)
        if report.get("status") != "RESET" or not report.get("ownershipVerified"):
            raise VerificationFailure("ISOLATED_RESET_FAILED")
        self.reset_completed = True
        return report

    # 盘点本次资源已清除且无关项目状态不变，保留镜像便于检查。
    def no_residue(self) -> dict:
        current = self.resource_names(self.project)
        named = self.docker("volume", "ls", "--filter", f"name=^{self.project}_", "--format", "{{.Name}}")
        if current["containers"] or current["volumes"] or named:
            raise VerificationFailure("ISOLATED_RESOURCES_REMAIN")
        after = self.unrelated_resources()
        if after != self.protected_before:
            raise VerificationFailure("PROTECTED_PROJECT_STATE_CHANGED")
        self.cleanup_verified = True
        return {"remainingContainers": 0, "remainingVolumes": 0, "protectedProjectsUnchanged": True,
                "minioImageRetainedForInspection": self.image}

    # 扫描本次报告的已知秘密；命中时先脱敏文件，再把本次检查判为失败。
    def secret_scan(self) -> dict:
        matches = 0
        files = 0
        for path in self.report_dir.rglob("*"):
            if not path.is_file():
                continue
            files += 1
            text = path.read_text(encoding="utf-8", errors="replace")
            protected = self.sanitize(text)
            if protected != text:
                matches += 1
                path.write_text(protected, encoding="utf-8")
        if matches:
            raise VerificationFailure("REPORT_SECRET_DETECTED_AND_REDACTED")
        return {"scannedFiles": files, "secretMatches": 0, "scope": "this_run_report_directory"}

    # 按模式执行冷构建、协议、重启和故障检查，成功清理，失败保留专属环境供诊断。
    def run(self) -> int:
        actions = [
            ("tooling", self.tooling), ("empty-environment", self.empty_environment),
            ("initialize", self.initialize), ("declared-volumes-absent", self.declared_volumes_absent),
            ("preflight", lambda: self.script("preflight-local.ps1")),
            ("minio-cold-build", self.cold_build), ("configure-built-image", self.select_built_image),
            ("start-six", self.start), ("identity-and-bindings", self.identities_and_bindings),
            ("internal-network", self.internal_network),
            ("restart.prepare", lambda: self.fixture("restart", "prepare")),
            ("restart.containers", lambda: self.compose("restart", timeout=120)),
            ("restart.start", self.start),
            ("restart.read", lambda: self.fixture("restart", "check-after-restart")),
            ("restart.cleanup", lambda: self.fixture("restart", "cleanup")),
        ]
        if self.args.mode == "full":
            for name, remove in (("stop-start", False), ("recreate", True)):
                actions += [
                    (name + ".prepare", lambda name=name: self.fixture(name, "prepare")),
                    (name + ".stop", lambda remove=remove: self.script("stop-local.ps1", *(["-RemoveContainers"] if remove else []), timeout=120)),
                    (name + ".start", self.start),
                    (name + ".read", lambda name=name: self.fixture(name, "check-after-restart")),
                    (name + ".cleanup", lambda name=name: self.fixture(name, "cleanup")),
                ]
            for service in SERVICES:
                actions += [
                    ("fault." + service + ".stop", lambda service=service: self.compose("stop", "--timeout", "30", service)),
                    ("fault." + service + ".diagnose", lambda service=service: self.diagnosis(ready=False, failed_service=service)),
                    ("fault." + service + ".recover", lambda service=service: self.recover_service(service)),
                ]
            actions += [("cleanup-protection", self.reject_protected_cleanup)]
        actions += [("ownership-before-cleanup", self.ownership), ("reset-isolated-project", self.reset),
                    ("no-resource-residue", self.no_residue), ("report-secret-scan", self.secret_scan)]
        self.expected = [name for name, _ in actions]
        if not self.report_dir.exists():
            self.report_dir.mkdir(parents=True, exist_ok=False)
        if any(self.report_dir.iterdir()):
            print(json.dumps({"status": "FAIL", "reason": "REPORT_DIRECTORY_NOT_EMPTY"}))
            return 2
        self.workspace.mkdir(parents=True, exist_ok=False)
        self.save()
        try:
            for name, action in actions:
                self.step(name, action)
        except VerificationFailure:
            if self.environment and not self.reset_completed:
                self.current_step = "failure-diagnosis"
                try:
                    self.script("diagnose-local.ps1", "-ReportFile", str(self.report_dir / "failure-diagnosis.json"), expected=1, timeout=30)
                except VerificationFailure:
                    pass
            # 失败时只保留本次隔离资源供诊断，不执行项目重置删除。
            self.secret_scan_safely()
            self.save()
            print(json.dumps({"status": "FAIL", "runId": self.run_id, "project": self.project,
                              "report": str(self.report_dir / "gate-result.json"), "resourcesPreserved": not self.reset_completed,
                              "cleanupVerified": self.cleanup_verified}))
            return 1
        self.save()
        print(json.dumps({"status": "PASS", "runId": self.run_id, "project": self.project,
                          "checks": len(self.steps), "report": str(self.report_dir / "gate-result.json")}))
        return 0

    # 在失败收尾中继续脱敏报告，把脱敏命中记录为失败而非覆盖原始状态。
    def secret_scan_safely(self) -> None:
        try:
            self.secret_scan()
        except VerificationFailure:
            self.steps.append({"stepId": "failure-report-redaction", "status": "FAIL", "elapsedSeconds": 0,
                               "reason": "REPORT_SECRET_DETECTED_AND_REDACTED"})


# 解析验收模式和显式本地 Docker 目标，入口异常只输出固定脱敏原因。
def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--report-directory", type=Path, required=True)
    parser.add_argument("--go-proxy", default="https://goproxy.cn")
    parser.add_argument("--mode", choices=("full", "fresh"), default="full")
    parser.add_argument("--keep-on-failure", action="store_true")
    target = parser.add_mutually_exclusive_group()
    target.add_argument("--docker-context")
    target.add_argument("--docker-host")
    args = parser.parse_args()
    proxy = urllib.parse.urlsplit(args.go_proxy)
    if proxy.scheme != "https" or not proxy.hostname or proxy.username or proxy.password or proxy.query or proxy.fragment:
        parser.error("go-proxy must be an HTTPS endpoint without credentials, query or fragment")
    if args.docker_host and not re.fullmatch(r"tcp://127\.0\.0\.1:[0-9]+|npipe://.+|unix:///.+", args.docker_host):
        parser.error("docker-host must identify an explicit local daemon")
    try:
        return Runner(args).run()
    except Exception:
        # 路径、请求正文、凭据与原始工具异常均不可直接输出到终端。
        print(json.dumps({"status": "FAIL", "reason": "VERIFICATION_INITIALIZATION_FAILED"}))
        return 2


if __name__ == "__main__":
    sys.exit(main())
