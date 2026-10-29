"""复现空库结构一致性、进程迁移竞争与有界连接池等待。"""
from __future__ import annotations

import hashlib
import io
import json
import subprocess
import time
import zipfile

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


class PersistenceChecks:
    """验证空库迁移一致性、并发启动、校验和漂移拒绝及连接池等待上限。"""

    def create_empty_database(self, name):
        """创建并登记本次专属空数据库，再准备迁移与运行账户的 schema 权限。

        Args:
            name: 本次新建并登记到待清理集合的隔离数据库名称。
        """
        from psycopg import sql
        with self.database() as administration:
            administration.execute(sql.SQL("CREATE DATABASE {} OWNER {}")
                                   .format(sql.Identifier(name), sql.Identifier(self.migrator_name)))
            self.created_databases.add(name)
        self.prepare_application_schema(name)

    def schema_structure(self, name):
        """读取列、约束和迁移历史，核对版本资源后生成可比较的数据库结构摘要。

        Args:
            name: 需要读取迁移结构与历史的隔离数据库名称。

        Returns:
            数据库结构摘要、列与约束以及迁移历史行数的证据。
        """
        with self.database(name) as connection:
            columns = connection.execute("""SELECT table_name,column_name,ordinal_position,column_default,
                is_nullable,data_type,character_maximum_length,is_identity,identity_generation
                FROM information_schema.columns WHERE table_schema='lisops'
                ORDER BY table_name,ordinal_position""").fetchall()
            constraints = connection.execute("""SELECT relation.relname,pg_get_constraintdef(rule.oid)
                FROM pg_constraint rule JOIN pg_class relation ON relation.oid=rule.conrelid
                JOIN pg_namespace area ON area.oid=relation.relnamespace
                WHERE area.nspname='lisops' ORDER BY relation.relname,pg_get_constraintdef(rule.oid)""").fetchall()
            versions = connection.execute("SELECT version,success,count(*) FROM lisops.flyway_schema_history GROUP BY version,success ORDER BY version,success").fetchall()
        migration_root = ROOT / "lisops-server/lisops-starter-persistence/src/main/resources/db/migration"
        expected_versions = sorted(path.name[1:].split("__", 1)[0] for path in migration_root.glob("V*__*.sql"))
        require(bool(expected_versions) and versions == [(version, True, 1) for version in expected_versions],
                "MIGRATION_HISTORY_DOES_NOT_MATCH_VERSIONED_RESOURCES")
        structure = {"columns": columns, "constraints": constraints}
        return {"sha256": hashlib.sha256(json.dumps(structure, sort_keys=True).encode()).hexdigest(),
                "tables": len(set(column[0] for column in columns)), "successfulVersionRows": len(expected_versions),
                "catalogStructure": structure}

    def persistence_runtime(self):
        """在独立空库并发启动两个控制面，比较迁移结构并汇总重启和连接池检查。

        Returns:
            并发迁移、重复启动、漂移拒绝和连接池超时的综合证据。
        """
        database_name = self.database_name + "_parallel"
        self.create_empty_database(database_name)
        overrides = {"LISOPS_DB_URL": f"jdbc:postgresql://127.0.0.1:25432/{database_name}"}
        started = time.monotonic()
        self.start_role("control-plane", 18087, "migration-a", overrides)
        self.start_role("control-plane", 18088, "migration-b", overrides)
        try:
            self.wait_for(lambda: self.ready(18087) and self.ready(18088), 120)
            parallel = self.schema_structure(database_name)
            original = self.schema_structure(self.database_name)
            require(parallel == original, "INDEPENDENT_EMPTY_DATABASE_SCHEMA_DRIFT")
        finally:
            self.stop_process("migration-a")
            self.stop_process("migration-b")
        self.wait_for(lambda: self.discovery_count() == 2, 60)
        restarts = self.assert_repeat_startup_history()
        drift = self.assert_tampered_startup_rejected()
        timeout = self.assert_pool_deadline()
        report = {"status": "PASS", "independentDatabases": 2, "structure": original,
                  "concurrentRoleProcesses": 2, "concurrentLaunchSeconds": round(time.monotonic() - started, 3),
                  "repeatedRestarts": restarts, "checksumStartupRejection": drift,
                  "connectionPoolUnavailable": timeout,
                  "detailedDriftLockTransactionAndVersionTests": "integration-junit.json"}
        write_json(self.report_dir / "migration-report.json", report)
        return report

    def assert_repeat_startup_history(self):
        """重复启动控制面，验证已执行迁移不会再次增加成功历史行。

        Returns:
            重复启动后迁移历史和结构均保持稳定的证据。
        """
        history = []
        for name in ("repeat-a", "repeat-b"):
            self.start_role("control-plane", 18086, name)
            try:
                self.wait_for(lambda: self.ready(18086), 120)
                history.append(self.schema_structure(self.database_name)["successfulVersionRows"])
            finally:
                self.stop_process(name)
            self.wait_for(lambda: self.discovery_count() == 2, 60)
        return {"successfulVersionRowsAfterEachRestart": history}

    def tampered_migration_jar(self):
        """只在工作目录复制并篡改 JAR 内迁移字节，构造校验和漂移负例。

        Returns:
            仅在本次工作区内修改迁移内容的 JAR 副本路径。
        """
        from verify_infrastructure import ROOT
        source = ROOT / "lisops-server/lisops-control-plane/target/lisops-control-plane-0.1.0-SNAPSHOT.jar"
        destination = self.workspace / "tampered-migration.jar"
        modified = 0
        with zipfile.ZipFile(source) as packaged, zipfile.ZipFile(destination, "w") as altered:
            for entry in packaged.infolist():
                content = packaged.read(entry.filename)
                if entry.filename.startswith("BOOT-INF/lib/lisops-starter-persistence-"):
                    changed = io.BytesIO()
                    with zipfile.ZipFile(io.BytesIO(content)) as shared, zipfile.ZipFile(changed, "w") as replacement:
                        for nested in shared.infolist():
                            resource = shared.read(nested.filename)
                            if nested.filename == "db/migration/V1__foundation_schema.sql":
                                resource += b"\n-- SYNTHETIC_CHECKSUM_DRIFT\n"
                                modified += 1
                            replacement.writestr(nested, resource)
                    content = changed.getvalue()
                altered.writestr(entry, content)
        require(modified == 1, "MIGRATION_BYTE_DRIFT_FIXTURE_NOT_CREATED")
        return destination

    def assert_tampered_startup_rejected(self):
        """验证漂移 JAR 在监听前失败，且原有业务行与迁移历史保持不变。

        Returns:
            迁移漂移被启动流程拒绝且正式历史没有变化的证据。
        """
        history_rows = self.schema_structure(self.database_name)["successfulVersionRows"]
        marker = "checksum-" + self.run_id
        status, created = self.json_request("/foundation/persistence/records", {"label": marker})
        require(status == 200 and created.get("code") == "OK", "MIGRATION_DRIFT_MARKER_INSERT_FAILED")
        row = created["data"]["id"]
        require(isinstance(row, str) and row.isascii() and row.isdigit()
                and 0 < int(row) <= 9223372036854775807 and str(int(row)) == row,
                "MIGRATION_DRIFT_MARKER_ID_NOT_CANONICAL")
        artifact = self.tampered_migration_jar()
        process = self.start_process("migration-drift", [self.java, "-Xmx192m", "-jar", artifact],
            {"LISOPS_HTTP_PORT": "18086", "LISOPS_INSTANCE_ID": self.fixture_environment + "-migration-drift"})
        listened, started = False, time.monotonic()
        while process.poll() is None and time.monotonic() - started < 45:
            listened |= self._port_open(18086)
            time.sleep(.05)
        code = process.poll()
        _, _, log_path = self.processes["migration-drift"]
        self.stop_process("migration-drift")
        require(code is not None and code != 0 and not listened, "CHANGED_MIGRATION_NOT_REJECTED_BEFORE_LISTEN")
        require("checksum mismatch" in log_path.read_text(encoding="utf-8").lower(), "MIGRATION_DRIFT_STARTUP_DIAGNOSTIC_MISSING")
        with self.database(self.database_name) as connection:
            retained = connection.execute("SELECT label FROM lisops.foundation_records WHERE id=%s", (row,)).fetchone()
            require(retained == (marker,), "MIGRATION_DRIFT_REMOVED_EXISTING_DATA")
            connection.execute("DELETE FROM lisops.foundation_records WHERE id=%s", (row,))
        require(self.schema_structure(self.database_name)["successfulVersionRows"] == history_rows, "MIGRATION_DRIFT_CHANGED_HISTORY")
        return {"exitCode": code, "listened": listened, "existingDataPreserved": True,
                "historyRows": history_rows, "elapsedSeconds": round(time.monotonic() - started, 3),
                "tamperedArtifactSha256": hashlib.sha256(artifact.read_bytes()).hexdigest()}

    def assert_pool_deadline(self):
        """仅断开测试客户端代理，验证数据库不可用时连接池按预算失败并能恢复。

        Returns:
            连接池耗尽时在预算内超时并恢复的证据。
        """
        self.proxies["database"].disconnect()
        # 等待 Hikari 的近期连接免校验窗口失效，再测量真实连接池等待时间。
        time.sleep(.6)
        started = time.monotonic()
        try:
            status, response = self.json_request("/foundation/persistence/schema")
            elapsed = time.monotonic() - started
            require(status == 503 and response["code"] == "PERSISTENCE_UNAVAILABLE", "DATABASE_FAILURE_NOT_STABLE_ERROR")
            require(1.5 <= elapsed <= 3.25, "DATABASE_POOL_WAIT_EXCEEDED_CONFIGURED_BUDGET")
        finally:
            self.proxies["database"].reconnect()
        self.wait_for(lambda: self.ready(18082) and self.ready(18084) and self.ready(18085), 60)
        return {"configuredWaitMs": 2000, "actualSeconds": round(elapsed, 3), "status": status, "poolMaximum": 4}
