"""多语言实际构建、共享契约与应被拒绝的 CI 用例。"""

from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import xml.etree.ElementTree as ET

from verify_infrastructure import ROOT, VerificationFailure, write_json

sys.path.insert(0, str(ROOT / "scripts"))
from contracts_openapi import SPEC, check_document, validate_response

ROLE_PORTS = {"api-gateway": 18081, "control-plane": 18082, "agent-gateway": 18083, "task-worker": 18084}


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


def locked_dependency_versions() -> dict[str, str]:
    """读取 AI 依赖清单，将锁定包名映射到精确版本。

    Returns:
        锁定清单中依赖包名称到精确版本号的映射。
    """
    manifest = json.loads((ROOT / "lisops-ai-service/dependencies.lock.json").read_text(encoding="utf-8"))
    return {artifact["name"]: artifact["version"]
            for artifact in manifest["artifacts"] + manifest["developmentArtifacts"]}


class BuildContractChecks:
    """协调多语言实际构建、生成契约校验与 CI 拒绝用例。"""

    def update_build_report(self, section: str, details: dict) -> dict:
        """按构建部分更新同一运行报告，保留先前已完成的检查证据。

        Args:
            section: 本次更新在综合构建报告中的节名称。
            details: 该节已经获得的结构化证据。

        Returns:
            原样返回已写入综合报告的 details。
        """
        destination = self.report_dir / "build-report.json"
        report = json.loads(destination.read_text(encoding="utf-8")) if destination.exists() else {"runId": self.run_id}
        report[section] = details
        write_json(destination, report)
        return details

    def build_python(self) -> dict:
        """创建全新虚拟环境，以哈希锁定依赖安装 AI 包并执行真实 Python 测试。

        Returns:
            全新虚拟环境、锁定依赖实际版本和真实测试数量的证据。
        """
        require(not self.args.skip_build, "FULL_BUILD_REQUIRED_FOR_ACCEPTANCE")
        require(sys.version_info[:3] == (3, 12, 10), "PYTHON_TOOLCHAIN_LOCK_MISMATCH")
        virtual_environment = self.workspace / "ai-venv"
        require(not virtual_environment.exists(), "CLEAN_AI_ENVIRONMENT_REQUIRED")
        self.command([sys.executable, "-m", "venv", str(virtual_environment)], timeout=120)
        self.ai_python = virtual_environment / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
        requirements = ROOT / "lisops-ai-service" / ("requirements-dev.windows.lock.txt" if os.name == "nt" else "requirements-dev.linux.lock.txt")
        self.command([str(self.ai_python), "-m", "pip", "install", "--no-cache-dir", "--require-hashes", "--index-url", "https://pypi.org/simple", "-r", str(requirements)], timeout=1200)
        package_copy = self.workspace / "ai-package"
        shutil.copytree(ROOT / "lisops-ai-service", package_copy, ignore=shutil.ignore_patterns("__pycache__", "*.egg-info", "build", ".venv"))
        self.command([str(self.ai_python), "-m", "pip", "install", "--no-cache-dir", "--no-deps", "--no-build-isolation", str(package_copy)], timeout=180)
        self.command([str(self.ai_python), "-m", "pip", "check"], timeout=60)
        actual = self.python_versions()
        tests = self.command([str(self.ai_python), "-m", "unittest", "discover", "-s", str(ROOT / "lisops-ai-service/tests"), "-v"], timeout=120)
        matched = re.search(r"Ran (\d+) tests?", tests)
        require(matched is not None and int(matched[1]) >= 14 and "skipped=" not in tests, "PYTHON_FOUNDATION_TESTS_MISSING_OR_SKIPPED")
        import_linter = virtual_environment / ("Scripts/lint-imports.exe" if os.name == "nt" else "bin/lint-imports")
        self.command([str(import_linter), "--config", str(ROOT / "lisops-ai-service/pyproject.toml"), "--no-cache"], timeout=60)
        return self.update_build_report("python", {"status": "PASS", "freshVirtualEnvironment": True, "packageCacheUsed": False, "hashLockedPackages": len(actual), "versions": actual, "tests": int(matched[1]), "requirementsSha256LF": hashlib.sha256(requirements.read_text(encoding="utf-8").encode()).hexdigest()})

    def python_versions(self) -> dict:
        """读取隔离 AI 环境中的实际包版本，并与依赖锁逐项比较。

        Returns:
            已经与锁定清单逐项匹配的实际安装版本。
        """
        expected = locked_dependency_versions()
        script = "import importlib.metadata as m,json; print(json.dumps({name:m.version(name) for name in " + repr(list(expected)) + "}))"
        actual = json.loads(self.command([str(self.ai_python), "-c", script]))
        require(actual == expected, "PYTHON_DEPENDENCY_LOCK_MISMATCH")
        return actual

    def build_web_go(self) -> dict:
        """使用隔离缓存构建并测试前端和 Go 探针，再核对二进制声明的协议与传输能力。

        Returns:
            前端及 Go 工具版本、独立缓存和探针二进制身份与摘要。
        """
        require(not self.args.skip_build, "FULL_BUILD_REQUIRED_FOR_ACCEPTANCE")
        npm = shutil.which("npm.cmd" if os.name == "nt" else "npm")
        require(npm is not None, "NPM_EXECUTABLE_REQUIRED")
        versions = {"node": self.command(["node", "--version"]), "npm": self.command([npm, "--version"]), "go": self.command(["go", "version"])}
        require(versions["node"] == "v24.15.0" and versions["npm"] == "11.12.1" and versions["go"].split()[2] == "go1.27.3", "WEB_GO_TOOLCHAIN_LOCK_MISMATCH")
        self.command([npm, "--prefix", "lisops-web", "ci", "--ignore-scripts", "--cache", str(self.workspace / "npm-cache")], timeout=600)
        self.command([npm, "--prefix", "lisops-web", "run", "lint"], timeout=180)
        self.command([npm, "--prefix", "lisops-web", "run", "build"], timeout=180)
        self.command([npm, "--prefix", "lisops-web", "test"], timeout=180)
        self.environment.update({"GOTOOLCHAIN": "local", "GOSUMDB": "sum.golang.org", "GOCACHE": str(self.workspace / "go-build-cache"), "GOMODCACHE": str(self.workspace / "go-module-cache")})
        for module in ("lisops-agent", "lisops-tools"):
            self.command(["go", "-C", module, "mod", "download"], timeout=600)
            self.command(["go", "-C", module, "mod", "verify"], timeout=180)
        powershell = shutil.which("pwsh")
        require(powershell is not None, "POWERSHELL_7_REQUIRED_FOR_DEPENDENCY_GATE")
        self.command([powershell, "-NoProfile", "-File", "lisops-agent/tools/check-dependencies.ps1"], timeout=300)
        self.command(["go", "-C", "lisops-agent", "test", "-count=1", "./..."], timeout=180)
        executable = self.workspace / ("lisops-agent.exe" if os.name == "nt" else "lisops-agent")
        self.command(["go", "-C", "lisops-agent", "build", "-o", str(executable), "./cmd/lisops-agent"], timeout=180)
        identity = json.loads(self.command([str(executable), "-version"]))
        require(identity.get("protocolVersion") == 1 and identity.get("transport") == "WSS", "GO_ENTRYPOINT_MISREPRESENTS_TRANSPORT")
        return self.update_build_report("webGo", {"status": "PASS", "versions": versions, "cleanNpmCache": True, "cleanGoCache": True, "webArchitecture": "ESLINT_PASS", "agentArchitecture": "DEPGUARD_LINUX_WINDOWS_POSITIVE_NEGATIVE_PASS", "toolModulesVerified": ["lisops-agent", "lisops-tools"], "agentIdentity": identity, "agentExecutableSha256": hashlib.sha256(executable.read_bytes()).hexdigest()})

    def contracts(self) -> dict:
        """检查共享 OpenAPI、生成文件与 protobuf 兼容性，并保存本次契约报告。

        Returns:
            OpenAPI、生成文件和 protobuf 兼容性检查证据。
        """
        document = json.loads(SPEC.read_text(encoding="utf-8"))
        check_document(document)
        tests = self.command([str(self.ai_python), "-m", "unittest", "discover", "-s", "tests/integration/foundation", "-p", "contracts_test.py", "-v"])
        require("Ran 8 tests" in tests and "skipped=" not in tests, "OPENAPI_CONTRACT_TESTS_MISSING_OR_SKIPPED")
        for generator in ("generate-openapi.py", "generate-identity-hosts-openapi.py", "contracts-agent.py", "generate-proto.py"):
            self.command([str(self.ai_python), "scripts/" + generator, "--check"], timeout=120)
        compatibility = json.loads(self.command([str(self.ai_python), "scripts/check-proto-compatibility.py", "--self-test"], timeout=120))
        require(len(compatibility) >= 5 and set(compatibility.values()) == {"PASS"}, "PROTO_COMPATIBILITY_CASES_INCOMPLETE")
        details = {"status": "PASS", "runId": self.run_id, "openapiTests": 8, "generatorsUnchanged": 3, "protobufCompatibility": compatibility, "agentSchema": "WSS model only; transport not implemented"}
        write_json(self.report_dir / "contract-report.json", details)
        return details

    def http_openapi(self) -> dict:
        """用运行中各角色的真实响应校验 OpenAPI，并检查导出的契约一致性。

        Returns:
            所有角色实际 HTTP 响应与公开合同一致的证据。
        """
        document = json.loads(SPEC.read_text(encoding="utf-8"))
        responses = []
        for role, port in ROLE_PORTS.items():
            for route in ("/livez", "/readyz", "/api/v1/identity"):
                status, encoded = self.http(f"http://127.0.0.1:{port}{route}")
                require(status == 200, "FOUNDATION_HTTP_ENDPOINT_NOT_READY")
                payload = json.loads(encoded)
                validate_response(document, route, status, payload)
                if route == "/api/v1/identity":
                    require(payload["data"]["role"] == role, "ROLE_HTTP_IDENTITY_MISMATCH")
                responses.append({"role": role, "route": route, "status": status, "schema": "PASS"})
            status, encoded = self.http(f"http://127.0.0.1:{port}/openapi.json")
            require(status == 200 and json.loads(encoded) == document, "RUNTIME_OPENAPI_EXPORT_DRIFT")
        details = {"status": "PASS", "liveResponses": responses, "matchingOpenApiExports": len(ROLE_PORTS)}
        destination = self.report_dir / "contract-report.json"
        report = json.loads(destination.read_text(encoding="utf-8"))
        report["runtimeHttp"] = details
        write_json(destination, report)
        return details

    def static_ci_negatives(self) -> dict:
        """运行 TypeScript、protobuf、秘密和公开配置拒绝用例，要求负例真实失败并清理。

        Returns:
            TypeScript、protobuf、秘密和公开配置负例的实际拒绝证据。
        """
        typescript_report = self.report_dir / "typescript-negative.json"
        self.command([str(self.ai_python), "scripts/contracts-ci-negative.py", "--report", str(typescript_report)], timeout=180)
        typescript = json.loads(typescript_report.read_text(encoding="utf-8"))
        require(typescript.get("status") == "PASS" and typescript.get("exitCode") != 0 and typescript.get("fixtureRemoved"), "TYPESCRIPT_NEGATIVE_NOT_REJECTED")
        proto = self.proto_negative()
        secret_report = self.report_dir / "public-secret-scan.json"
        config_report = self.report_dir / "public-config-scan.json"
        for script, report in (("check-secrets.py", secret_report), ("check-public-config.py", config_report)):
            self.command([str(self.ai_python), "scripts/" + script, "--report", str(report), "--negative-self-test"], timeout=120)
        secret = json.loads(secret_report.read_text(encoding="utf-8"))
        require(secret.get("status") == "PASS" and secret.get("negativeSelfTest", {}).get("rejectedExitCode") == 1, "SECRET_NEGATIVE_NOT_REJECTED")
        return {"status": "PASS", "runId": self.run_id, "typescript": typescript, "proto": proto, "secrets": secret["negativeSelfTest"], "publicConfiguration": json.loads(config_report.read_text(encoding="utf-8"))["negativeSelfTest"]}

    def ci_negatives(self) -> dict:
        """汇总静态 CI 负例与最新迁移校验和拒绝证据。

        Returns:
            静态负例与迁移漂移负例的综合报告。
        """
        details = self.static_ci_negatives()
        details["migration"] = self.migration_negative_evidence()
        write_json(self.report_dir / "ci-negative-cases.json", details)
        return details

    def ci_build_negatives(self) -> dict:
        """只汇总构建范围的负例，不将其标记为完整联调验收。

        Returns:
            仅包含构建范围负例的综合报告。
        """
        details = {"scope": "BUILD_ONLY", **self.static_ci_negatives()}
        write_json(self.report_dir / "build-ci-negative-cases.json", details)
        return details

    def proto_negative(self) -> dict:
        """在隔离副本复用 protobuf 字段号，验证兼容检查给出预期拒绝。

        Returns:
            隔离副本中 protobuf 字段复用被拒绝的证据。
        """
        source = (ROOT / "contracts/proto/lisops/ai/v1/diagnosis.proto").read_text(encoding="utf-8")
        require(source.count("string host_id = 3;") == 1, "PROTO_NEGATIVE_FIXTURE_SOURCE_CHANGED")
        candidate = self.workspace / "incompatible-proto/diagnosis.proto"
        candidate.parent.mkdir(parents=True, exist_ok=False)
        candidate.write_text(source.replace("string host_id = 3;", "int64 renamed_host = 3;"), encoding="utf-8")
        output = self.command([str(self.ai_python), "scripts/check-proto-compatibility.py", "--candidate", str(candidate)], expected=1, timeout=120)
        require("reused field number 3" in output, "PROTO_NEGATIVE_DIAGNOSTIC_MISSING")
        return {"status": "PASS", "exitCode": 1, "reason": "INCOMPATIBLE_FIELD_NUMBER_REUSE"}

    def migration_negative_evidence(self) -> dict:
        """从本次执行后的 JUnit 报告提取迁移漂移拒绝证据，排除陈旧或跳过结果。

        Returns:
            本次新鲜成功 JUnit 迁移漂移负例的方法名、报告路径和耗时。

        Raises:
            VerificationFailure: 未找到本次生成且成功执行的迁移漂移负例报告。
        """
        require(hasattr(self, "integration_started_epoch"), "JUNIT_EXECUTION_TIMESTAMP_REQUIRED")
        reports = ROOT / "lisops-server/lisops-starter-persistence/target"
        matches = list(reports.glob("*-reports/TEST-*DatabaseFoundationIntegrationTest.xml"))
        method = "checksumDriftIsRejectedWithoutDeletingExistingRows"
        for report in sorted(matches, key=lambda path: path.stat().st_mtime, reverse=True):
            if report.stat().st_mtime < self.integration_started_epoch:
                continue
            suite = ET.parse(report).getroot()
            cases = [case for case in suite.iter("testcase") if case.get("name") == method]
            if len(cases) != 1:
                continue
            require(not any(cases[0].find(tag) is not None for tag in ("failure", "error", "skipped")), "MIGRATION_NEGATIVE_JUNIT_FAILED_OR_SKIPPED")
            return {"status": "PASS", "junitMethod": method, "report": report.relative_to(ROOT).as_posix(), "executedSeconds": float(cases[0].get("time", "0"))}
        raise VerificationFailure("FRESH_MIGRATION_DRIFT_JUNIT_EVIDENCE_MISSING")
