"""创建真实恢复签名与每个进程独立的受限引导文件。"""
from __future__ import annotations

import secrets

from verify_infrastructure import ROOT, VerificationFailure


# 为本次运行创建真实恢复签名和进程独立的受保护引导文件。
class SecurityFixtures:
    # 创建独立可信恢复目录和密钥材料，仅把公共验证信息与运行时秘密传给子进程。
    def security_environment(self):
        recovery_directory = (self.workspace / "trusted-recovery").resolve()
        recovery_directory.mkdir(exist_ok=False)
        public_key = self.security_fixture_command("recovery", recovery_directory)
        if not public_key or "\n" in public_key:
            raise VerificationFailure("RECOVERY_FIXTURE_PUBLIC_KEY_INVALID")
        self.bootstrap_files = {}
        return {"LISOPS_BROWSER_ORIGINS": "http://127.0.0.1:18081",
                "LISOPS_BROWSER_LOCAL_LOOPBACK_HTTP": "true",
                "LISOPS_BROWSER_SERVICE_TOKEN": secrets.token_hex(32),
                "LISOPS_RECOVERY_DIRECTORY": str(recovery_directory),
                "LISOPS_RECOVERY_PUBLIC_KEY": public_key,
                "LISOPS_RECOVERY_KEY_ID": "foundation-fixture",
                "LISOPS_BOOTSTRAP_USERNAME": "fixture-admin"}

    # 使用 JDK 21 源文件模式执行仓库内安全材料生成器。
    def security_fixture_command(self, mode, destination):
        source = ROOT / "scripts/verify/fixtures/FoundationSecurityFixture.java"
        return self.command([str(self.java), "--source", "21", str(source), mode, str(destination)], timeout=30)

    # 只为控制面创建独立引导密码文件，生成后立即移除临时环境中的明文。
    def security_role_environment(self, role, instance):
        if role != "control-plane":
            return {}
        if instance in self.processes:
            raise VerificationFailure("DUPLICATE_FIXTURE_PROCESS")
        password_file = (self.workspace / ("bootstrap-" + instance + "-" + secrets.token_hex(6) + ".txt")).resolve()
        password = secrets.token_urlsafe(32)
        self.additional_secrets.add(password)
        self.environment["LISOPS_FIXTURE_BOOTSTRAP_PASSWORD"] = password
        try:
            self.security_fixture_command("bootstrap", password_file)
        finally:
            # 生成器只在此次调用中读取明文；后续角色进程通过受保护文件取用密码。
            self.environment.pop("LISOPS_FIXTURE_BOOTSTRAP_PASSWORD", None)
        self.bootstrap_files[instance] = password_file
        return {"LISOPS_BOOTSTRAP_PASSWORD_FILE": str(password_file)}

    # 在角色停止后删除本次登记的引导密码文件。
    def remove_bootstrap_fixture(self, instance):
        password_file = getattr(self, "bootstrap_files", {}).pop(instance, None)
        if password_file is not None:
            password_file.unlink(missing_ok=True)
