"""全新验收环境、隔离 Maven 状态与真实 Java 构建断言。"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import sys
import time
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile

from verify_infrastructure import LOCAL, ROOT, VerificationFailure, check_dependencies, write_json
from foundation_maven_settings import explicit_mirror_settings

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
FRAMEWORK = {"java.version": "21", "maven.compiler.release": "21", "spring-boot.version": "3.5.16",
             "spring-cloud.version": "2025.0.0", "spring-cloud-alibaba.version": "2025.0.0.0",
             "grpc.version": "1.84.0", "mybatis-plus.version": "3.5.17"}
PLUGINS = {"maven-compiler-plugin": "3.14.1", "maven-surefire-plugin": "3.5.6",
           "maven-failsafe-plugin": "3.5.6", "maven-enforcer-plugin": "3.5.0",
           "spring-boot-maven-plugin": "3.5.16"}
DEPENDENCIES = {"org.springframework.boot:spring-boot": "3.5.16",
                "com.alibaba.nacos:nacos-client": "3.0.3", "io.grpc:grpc-stub": "1.84.0",
                "com.baomidou:mybatis-plus-spring-boot3-starter": "3.5.17",
                "org.flywaydb:flyway-core": "11.7.2", "org.flywaydb:flyway-database-postgresql": "11.7.2",
                "org.postgresql:postgresql": "42.7.11", "com.zaxxer:HikariCP": "6.3.3",
                "com.rabbitmq:amqp-client": "5.25.0", "org.springframework.amqp:spring-rabbit": "3.2.12",
                "io.minio:minio": "8.5.17", "com.google.protobuf:protobuf-java": "4.35.1"}
ENTRYPOINTS = {"api-gateway": "io.lisops.apigateway.ApiGatewayApplication",
               "control-plane": "io.lisops.controlplane.ControlPlaneApplication",
               "agent-gateway": "io.lisops.agentgateway.AgentGatewayApplication",
               "task-worker": "io.lisops.taskworker.TaskWorkerApplication"}


SHARED_MODULES = ("lisops-shared-contracts", "lisops-platform-starter",
                  "lisops-starter-discovery-remote", "lisops-starter-redis", "lisops-starter-amqp",
                  "lisops-starter-persistence", "lisops-starter-ai-grpc", "lisops-starter-object-storage",
                  "lisops-starter-timeseries", "lisops-starter-browser-security")
REACTOR_MODULES = (*SHARED_MODULES, *("lisops-" + role for role in ENTRYPOINTS))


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


def powershell_literal(value: str) -> str:
    """将字符串编码为 PowerShell 单引号字面量，防止路径或参数参与表达式执行。

    Args:
        value: 需要安全放入 PowerShell 单引号字面量的字符串。

    Returns:
        包含外层单引号且内部单引号已转义的 PowerShell 字面量。
    """
    return "'" + value.replace("'", "''") + "'"


class CleanBuildChecks:
    """为验收建立空 Maven 状态，并核对实际 Java 依赖、产物和测试证据。"""

    def prepare_clean_build(self) -> dict:
        """在确定工具链并创建工作目录后、准备依赖前调用一次，建立全新隔离构建状态。

        Returns:
            本次全新工作区、空 Maven 仓库和包装器缓存的证明。
        """
        bootstrap_path = Path(os.environ.get("LISOPS_VERIFIER_BOOTSTRAP_REPORT", ""))
        require(bootstrap_path.is_file(), "VERIFIER_BOOTSTRAP_REQUIRED")
        require(sys.version_info[:3] == (3, 12, 10), "PYTHON_TOOLCHAIN_LOCK_MISMATCH")
        require(Path(sys.prefix).resolve() == (bootstrap_path.parent / "venv").resolve(), "FRESH_VERIFIER_VENV_REQUIRED")
        bootstrap = json.loads(bootstrap_path.read_text(encoding="utf-8-sig"))
        lock = ROOT / "scripts/verify/requirements-infrastructure.txt"
        require(bootstrap.get("status") == "PASS" and bootstrap.get("hashLockedInstallation") is True
                and bootstrap.get("requirementsSha256LF") == hashlib.sha256(lock.read_text(encoding="utf-8").encode()).hexdigest(),
                "VERIFIER_BOOTSTRAP_ATTESTATION_INVALID")
        check_dependencies()
        self.maven_repository = self.workspace / "maven-repository"
        self.maven_wrapper_home = self.workspace / "maven-wrapper-home"
        for directory in (self.maven_repository, self.maven_wrapper_home):
            directory.mkdir(exist_ok=False)
            require(not any(directory.iterdir()), "EMPTY_MAVEN_STATE_REQUIRED")
        self.maven_settings = self.workspace / "maven-settings.xml"
        supplied_settings = getattr(self.args, "maven_settings_file", None)
        if supplied_settings:
            generated_settings, redactions = explicit_mirror_settings(supplied_settings)
            self.additional_secrets.update(redactions)
            self.maven_settings.write_text(generated_settings, encoding="utf-8")
            self.maven_user_settings = supplied_settings.resolve()
        else:
            self.maven_settings.write_text(
                '<settings xmlns="http://maven.apache.org/SETTINGS/1.2.0"><mirrors><mirror>'
                '<id>locked-central</id><mirrorOf>*</mirrorOf><url>https://repo.maven.apache.org/maven2</url>'
                '</mirror></mirrors></settings>\n', encoding="utf-8")
            self.maven_user_settings = self.maven_settings
        self.maven_commands = []
        details = {"status": "PASS", "verifier": bootstrap, "repositoryInitiallyEmpty": True,
                   "wrapperCacheInitiallyEmpty": True, "ambientSettingsUsed": False,
                   "explicitUserSettingsUsed": bool(supplied_settings), "credentialsCopied": False}
        write_json(self.report_dir / "clean-build-environment.json", {"runId": self.run_id, **details})
        return details

    def clean_maven(self, goals, *, timeout=1200, expected=0, java_home=None, directory=None) -> str:
        """显式指定本次仓库、包装器目录和镜像配置执行 Maven，完成后恢复验收器环境。

        Args:
            goals: 交给 Maven 的目标字符串或参数列表，字符串按命令参数规则拆分。
            timeout: 等待当前操作完成的最长秒数。
            expected: 期望的 Maven 进程退出码，非零用于必须失败的负例。
            java_home: 本次 Maven 调用使用的 JDK 根目录；未指定时使用验收器选定的 JDK。
            directory: Maven 的工作目录；未指定时使用仓库根目录。

        Returns:
            经过当前验收器脱敏的 Maven 命令输出。
        """
        require(hasattr(self, "maven_repository"), "CLEAN_MAVEN_STATE_NOT_PREPARED")
        working_directory = Path(directory or ROOT / "lisops-server").resolve()
        home = Path(java_home or self.java_home)
        executable = home / "bin" / ("java.exe" if os.name == "nt" else "java")
        require(executable.is_file(), "JAVA_NEGATIVE_TOOLCHAIN_REQUIRED")
        arguments = shlex.split(goals) if isinstance(goals, str) else list(goals)
        fixed = ["-B", "-ntp", "-s", str(self.maven_user_settings), "-gs", str(self.maven_settings),
                 "-Dmaven.repo.local=" + str(self.maven_repository), "-Dstyle.color=never",
                 "-Daether.connector.connectTimeout=15000", "-Daether.connector.requestTimeout=60000"]
        launcher = working_directory / ("mvnw.cmd" if os.name == "nt" else "mvnw")
        script = ("Set-Location -LiteralPath " + powershell_literal(str(working_directory)) + "\n& "
                  + powershell_literal(str(launcher)) + " "
                  + " ".join(powershell_literal(str(argument)) for argument in fixed + arguments)
                  + "\nexit $LASTEXITCODE")
        overrides = {name: "" for name in ("MAVEN_ARGS", "MAVEN_OPTS", "MAVEN_CONFIG", "MAVEN_HOME", "M2_HOME",
                     "MVNW_REPOURL", "MVNW_USERNAME", "MVNW_PASSWORD", "MVNW_VERBOSE",
                     "JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS")}
        overrides.update({"JAVA_HOME": str(home), "MAVEN_USER_HOME": str(self.maven_wrapper_home), "MAVEN_SKIP_RC": "1"})
        # 隔离子命令可见的 Maven/JDK 选项，避免机器上其他项目的配置渗入；finally 原样恢复。
        saved = self.environment.copy()
        started = time.monotonic()
        self.environment.update(overrides)
        try:
            output = self.command([self.pwsh or "pwsh", "-NoProfile", "-Command", script], timeout=timeout, expected=expected)
            self.maven_commands.append({"goals": arguments, "exitCode": expected,
                                        "elapsedSeconds": round(time.monotonic() - started, 3),
                                        "log": f"{self.sequence:03d}-{self.current_step}.log"})
            return output
        finally:
            self.environment.clear()
            self.environment.update(saved)

    def prepare_managed_dependencies(self) -> dict:
        """在 Compose 启动受管环境前构建隔离 MinIO 镜像，并核对来源及临时源码清理。

        Returns:
            冷构建 MinIO 的镜像身份及原始资源不存在的证据。
        """
        require(not self.existing, "MANAGED_DEPENDENCIES_ONLY")
        require(self.pwsh and self.docker_executable, "REQUIRED_EXECUTABLE_UNAVAILABLE")
        docker = json.loads(self.docker("info", "--format", "{{json .}}"))
        require(docker.get("OSType") == "linux" and docker.get("Architecture") in ("amd64", "x86_64"), "DOCKER_PLATFORM_MISMATCH")
        self.empty_environment()
        self.initialize()
        self.declared_volumes_absent()
        proxy = os.environ.get("LISOPS_BUILD_GO_PROXY", "https://proxy.golang.org")
        parsed = urllib.parse.urlsplit(proxy)
        require(parsed.scheme == "https" and parsed.netloc and not parsed.username and not parsed.password
                and not parsed.query and not parsed.fragment, "GO_PROXY_ENDPOINT_INVALID")
        self.command([self.pwsh, "-NoProfile", "-File", str(LOCAL / "build-minio.ps1"), "-Image", self.image,
                      "-BuildRoot", str(self.build_root), "-GoProxy", proxy,
                      "-BuildInfoPath", str(self.report_dir / "minio-build-info.json"),
                      "-DependencyManifestPath", str(self.report_dir / "minio-dependencies.json"),
                      "-TimeoutSeconds", "1800", *self.target_arguments()], timeout=1800)
        info = json.loads((self.report_dir / "minio-build-info.json").read_text(encoding="utf-8-sig"))
        image_id = self.docker("image", "inspect", "--format", "{{.Id}}", self.image)
        require(re.fullmatch(r"sha256:[a-f0-9]{64}", image_id) is not None and info.get("verifiedImageId") == image_id
                and info.get("status") == "verified" and info.get("runtimeUidGid") == "10001:10001"
                and info.get("sourceCommit") == "9e49d5e7a648f00e26f2246f4dc28e6b07f8c84a"
                and info.get("release") == "RELEASE.2025-10-15T17-29-55Z"
                and info.get("temporarySourceAndCachesRemoved") and not self.build_root.exists()
                and info.get("elapsedSeconds", 1801) <= 1800, "BUILT_IMAGE_ATTESTATION_INVALID")
        self.select_built_image()
        self.script("start-local.ps1", "-TimeoutSeconds", "300", timeout=310)
        return {"coldMinioBuild": True, "imageId": image_id, "initialResourcesAbsent": True}

    def build_java_clean(self) -> dict:
        """先证明旧产物已清除，再执行构建、依赖、打包、测试和拒绝用例检查。

        Returns:
            锁定依赖、各角色制品、字节码版本、单元测试和负例的综合报告。
        """
        require(not self.args.skip_build, "FULL_BUILD_REQUIRED_FOR_ACCEPTANCE")
        self.clean_maven("clean")
        clean_proof = self.prove_java_clean()
        started = time.time()
        self.clean_maven("verify")
        effective = self.workspace / "effective-pom.xml"
        self.clean_maven(["help:effective-pom", "-Doutput=" + str(effective)])
        self.clean_maven(["dependency:tree", "-DoutputFile=target/dependency-tree.txt", "-Dverbose"])
        dependencies = self.java_dependency_checks(effective)
        artifacts = self.java_artifact_checks(clean_proof)
        unit_tests = self.java_unit_checks(started)
        negatives = self.java_build_negatives()
        return self.update_build_report("java", {"status": "PASS", "freshRepositoryAndWrapperCache": True,
            "cleanProof": clean_proof,
            "effectivePomSha256": hashlib.sha256(effective.read_bytes()).hexdigest(), "lockedDependencies": dependencies,
            "framework": FRAMEWORK, "plugins": PLUGINS, "rolesBuilt": len(artifacts), "artifacts": artifacts,
            "bytecodeMajor": self.bytecode_major(), "unitTests": unit_tests, "negativeCases": negatives,
            "mavenCommands": list(self.maven_commands)})

    def prove_java_clean(self) -> dict:
        # target 不存在可排除旧 class、归档和测试报告；可重现构建的归档时间戳本身不能证明新鲜度。
        """以各模块 target 目录不存在作为无旧产物证明，避免仅凭可重现时间戳判断新鲜度。

        Returns:
            所有 Java 模块 target 目录均不存在的清理证明。
        """
        modules = [Path("lisops-server")]
        modules.extend(Path("lisops-server") / module for module in REACTOR_MODULES)
        targets = []
        for module in modules:
            relative = module / "target"
            target = ROOT / relative
            targets.append({"target": relative.as_posix(), "absentAfterClean": not target.exists() and not target.is_symlink()})
        clean = all(target["absentAfterClean"] for target in targets)
        proof = {"status": "PASS" if clean else "FAIL", "method": "TARGET_DIRECTORY_ABSENCE", "targets": targets}
        self.update_build_report("javaClean", proof)
        require(clean, "JAVA_CLEAN_TARGET_REMAINS")
        return proof

    def java_dependency_checks(self, effective: Path) -> dict:
        """比较 effective POM、插件和实际依赖树，检查锁定版本与单一选定版本。

        Args:
            effective: 本次生成的 effective POM 文件路径。

        Returns:
            已经核对的锁定依赖坐标到版本映射副本。
        """
        document = ET.parse(effective).getroot()
        projects = [document] if document.tag.endswith("}project") else document.findall("m:project", NS)
        require({project.findtext("m:artifactId", namespaces=NS) for project in projects}
                == {"lisops-server", *REACTOR_MODULES}, "EFFECTIVE_POM_REACTOR_INCOMPLETE")
        for project in projects:
            properties = project.find("m:properties", NS)
            require(properties is not None and all(properties.findtext("m:" + key, namespaces=NS) == version
                    for key, version in FRAMEWORK.items()), "EFFECTIVE_FRAMEWORK_VERSION_DRIFT")
        for artifact, expected in PLUGINS.items():
            versions = {plugin.findtext("m:version", namespaces=NS) for project in projects
                        for plugin in project.findall(".//m:plugin", NS)
                        if plugin.findtext("m:artifactId", namespaces=NS) == artifact}
            require(versions == {expected}, "EFFECTIVE_PLUGIN_VERSION_DRIFT")
        selected = {}
        tree_files = list((ROOT / "lisops-server").glob("*/target/dependency-tree.txt"))
        require({tree.parent.parent.name for tree in tree_files} == set(REACTOR_MODULES),
                "DEPENDENCY_TREE_REACTOR_INCOMPLETE")
        coordinate = re.compile(r"([\w.-]+):([\w.-]+):(jar|pom|test-jar):(?:[\w.-]+:)?([^:\s]+):(compile|runtime|test|provided|system)")
        for tree in tree_files:
            for line in tree.read_text(encoding="utf-8").splitlines():
                if "omitted for" in line:
                    continue
                match = coordinate.search(line)
                if match:
                    key = match[1] + ":" + match[2]
                    selected.setdefault(key, set()).add(match[4])
        require(all(len(versions) == 1 for versions in selected.values()), "SELECTED_DEPENDENCY_VERSION_CONFLICT")
        require(all(selected.get(key) == {version} for key, version in DEPENDENCIES.items()), "RESOLVED_DEPENDENCY_LOCK_DRIFT")
        return DEPENDENCIES.copy()

    def java_artifact_checks(self, clean_proof: dict) -> list[dict]:
        """检查本次角色 JAR 的启动入口和 JDK 21 字节码，并记录产物摘要。

        Args:
            clean_proof: 构建前各模块没有旧 target 目录的证明。

        Returns:
            本次各角色 JAR 的入口、文件摘要和字节码版本证据列表。
        """
        require(clean_proof["status"] == "PASS", "JAVA_CLEAN_PROOF_REQUIRED")
        clean_targets = {target["target"] for target in clean_proof["targets"] if target["absentAfterClean"]}
        artifacts = []
        for role, main_class in ENTRYPOINTS.items():
            relative = Path(f"lisops-server/lisops-{role}/target/lisops-{role}-0.1.0-SNAPSHOT.jar")
            artifact = ROOT / relative
            require(relative.parent.as_posix() in clean_targets and artifact.is_file(), "FRESH_ROLE_ARTIFACT_REQUIRED")
            with zipfile.ZipFile(artifact) as archive:
                manifest = archive.read("META-INF/MANIFEST.MF").decode().replace("\r\n ", "").replace("\n ", "")
                fields = dict(line.split(": ", 1) for line in manifest.splitlines() if ": " in line)
                require(fields.get("Start-Class") == main_class and fields.get("Main-Class") == "org.springframework.boot.loader.launch.JarLauncher", "ROLE_MANIFEST_ENTRYPOINT_MISMATCH")
                content = archive.read("BOOT-INF/classes/" + main_class.replace(".", "/") + ".class")
                require(content[:4] == b"\xca\xfe\xba\xbe" and int.from_bytes(content[6:8], "big") == 65, "ROLE_BYTECODE_RELEASE_MISMATCH")
            artifacts.append({"role": role, "artifact": relative.as_posix(), "sha256": hashlib.sha256(artifact.read_bytes()).hexdigest(),
                              "classMajor": 65, "startClass": main_class, "absentAfterClean": True})
        return artifacts

    def java_unit_checks(self, started: float) -> dict:
        """统计本次构建产生的有效 JUnit 用例，拒绝陈旧、失败、出错或跳过报告。

        Args:
            started: 本次 Java 构建开始时的 Unix 时间戳秒数，用于排除旧报告。

        Returns:
            本次 JUnit 测试数量、零失败与零跳过结果及套件列表。
        """
        reports = list((ROOT / "lisops-server").glob("*/target/surefire-reports/TEST-*.xml"))
        count = 0
        suites = []
        for report in reports:
            require(report.stat().st_mtime >= started - 1, "STALE_JAVA_UNIT_TEST_REPORT")
            suite = ET.parse(report).getroot()
            cases = list(suite.iter("testcase"))
            require(cases and not any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")), "JAVA_UNIT_TEST_FAILED_OR_SKIPPED")
            count += len(cases)
            suites.append(suite.get("name"))
        require(count >= 12 and len(suites) >= 4, "JAVA_FOUNDATION_UNIT_TESTS_INCOMPLETE")
        return {"tests": count, "failed": 0, "skipped": 0, "suites": suites}

    def java_build_negatives(self) -> dict:
        """用旧 JDK、版本覆盖和隔离副本缺失入口验证构建拒绝，不修改正式源码。

        Returns:
            旧 JDK、依赖版本覆盖和缺少入口负例的拒绝证据。
        """
        cases = {}
        for version in (8, 17):
            home = os.environ.get(f"LISOPS_JDK{version}_HOME") or os.environ.get(f"JAVA_HOME_{version}_X64")
            require(bool(home), "JAVA_NEGATIVE_TOOLCHAIN_REQUIRED")
            output = self.clean_maven(["-N", "validate"], java_home=home, expected=1, timeout=180)
            require("LisOps requires JDK 21" in output, "JDK_REJECTION_DIAGNOSTIC_MISSING")
            cases[f"jdk{version}"] = {"exitCode": 1, "reason": "JDK21_REQUIRED"}
        output = self.clean_maven(["-N", "validate", "-Dspring-boot.version=3.5.15"], expected=1, timeout=180)
        require('Property "spring-boot.version"' in output and "3.5.15" in output, "BOM_OVERRIDE_REJECTION_DIAGNOSTIC_MISSING")
        cases["versionOverride"] = {"exitCode": 1, "reason": "LOCKED_BOM_VERSION_REQUIRED"}
        fixture = self.workspace / "missing-entrypoint"
        shutil.copytree(ROOT / "lisops-server", fixture / "lisops-server", ignore=shutil.ignore_patterns("target", ".git"))
        shutil.copytree(ROOT / "contracts", fixture / "contracts")
        (fixture / "lisops-server/lisops-api-gateway/src/main/java/io/lisops/apigateway/ApiGatewayApplication.java").unlink()
        output = self.clean_maven(["-pl", "lisops-api-gateway", "-am", "-DskipTests", "package"],
                                  directory=fixture / "lisops-server", expected=1, timeout=600)
        require("compiled entrypoint is required" in output, "MISSING_MAIN_CLASS_NOT_REJECTED_AT_PACKAGING")
        cases["missingMainClass"] = {"exitCode": 1, "reason": "COMPILED_ROLE_ENTRYPOINT_REQUIRED", "productionSourcesModified": False}
        write_json(self.report_dir / "java-build-negative-cases.json", {"runId": self.run_id, "status": "PASS", "cases": cases})
        return cases
