"""验证真实适配器的序列化、失败时限、幂等与恢复。"""
from __future__ import annotations

import hashlib
import json
import time

from verify_infrastructure import VerificationFailure, write_json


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


class AdapterChecks:
    """验证真实基础设施适配器的序列化、超时、幂等和故障恢复。"""

    def client_checks(self):
        """汇总 Redis、对象存储、消息和数据库权限检查，并保存适配器报告。

        Returns:
            Redis、对象存储、指标、消息和数据库权限检查的汇总证据。
        """
        redis = self.redis_adapter_checks()
        storage = self.storage_adapter_checks()
        broker = self.broker_adapter_checks()
        permissions = self.runtime_database_permissions()
        report = {"status": "PASS", "redis": redis, "storageAndMetrics": storage,
                  "broker": broker, "runtimePermissions": permissions}
        write_json(self.report_dir / "client-adapters-report.json", report)
        return report

    def redis_adapter_checks(self):
        """验证两种 Redis 结构、TTL 和环境隔离，并通过本次代理检查断连失败上限与恢复。

        Returns:
            结构还原、TTL、环境隔离、损坏文档拒绝和超时恢复证据。
        """
        import redis
        cache = redis.Redis(host="127.0.0.1", port=16379, password=self.environment["REDIS_PASSWORD"], socket_timeout=2)
        try:
            for route, structure in (("/redis", "DOCUMENT"), ("/redis/hash", "HASH")):
                key = "fixture-" + structure.lower()
                status, stored = self.json_request("/internal/foundation" + route,
                    {"key": key, "text": "synthetic-" + structure, "ttlSeconds": 1})
                require(status == 200 and stored["data"] == {"text": "synthetic-" + structure, "revision": 1},
                        "REDIS_TYPED_ROUNDTRIP_FAILED")
                self.wait_for(lambda: cache.exists("lisops:" + self.fixture_environment + ":" + key) == 0, 5)
                status, expired = self.json_request("/internal/foundation/redis/read", {"key": key, "structure": structure})
                require(status == 200 and expired["data"] is None, "REDIS_EXPIRED_VALUE_RESTORED")
            status, isolated = self.json_request("/internal/foundation/redis/isolation",
                {"key": "isolation", "primaryText": "primary", "secondaryText": "secondary", "ttlSeconds": 10})
            require(status == 200 and isolated["data"] == {"primary": {"text": "primary", "revision": 1},
                    "secondary": {"text": "secondary", "revision": 1}}, "JAVA_REDIS_ENVIRONMENT_ISOLATION_FAILED")
            rejected = self.redis_bad_documents(cache)
            self.proxies["redis"].disconnect()
            started = time.monotonic()
            try:
                status, failure = self.json_request("/internal/foundation/redis/read", {"key": "unavailable", "structure": "DOCUMENT"})
                elapsed = time.monotonic() - started
                require(status == 503 and failure["code"] == "REDIS_UNAVAILABLE", "REDIS_UNAVAILABLE_NOT_EXPLICIT")
                require(elapsed <= 2.5, "REDIS_COMMAND_TIMEOUT_EXCEEDED")
            finally:
                self.proxies["redis"].reconnect()
            self.wait_for(lambda: self.ready(18081) and self.ready(18082) and self.ready(18083), 30)
            return {"javaStructuresRestored": ["DOCUMENT", "HASH"], "ttlExpiredBothStructures": True,
                    "javaEnvironmentIsolation": True, "malformedDocumentsRejected": rejected,
                    "unavailableStatus": status, "unavailableSeconds": round(elapsed, 3), "commandTimeoutMs": 1000}
        finally:
            cache.close()

    def redis_bad_documents(self, cache):
        """在专属测试键写入畸形文档，验证 Java 解码边界拒绝未知格式和字段。

        Args:
            cache: 当前隔离环境的 Redis 客户端，用于写入故意损坏的缓存文档。

        Returns:
            被 Java 缓存边界拒绝的损坏文档数量。
        """
        key = "lisops:" + self.fixture_environment + ":malformed"
        documents = ["invalid-json", json.dumps({"format": "unknown", "document": {"text": "safe", "revision": 1}}),
                     json.dumps({"format": "lisops.document.v1", "document": {"@class": "java.lang.ProcessBuilder", "text": "safe", "revision": 1}}),
                     json.dumps({"format": "lisops.document.v1", "document": {"text": "safe"}})]
        for document in documents:
            cache.set(key, document, ex=30)
            status, rejected = self.json_request("/internal/foundation/redis/read", {"key": "malformed", "structure": "DOCUMENT"})
            require(status == 502 and rejected["code"] == "REDIS_DATA_INVALID", "REDIS_UNKNOWN_SERIALIZATION_ACCEPTED")
        cache.delete(key)
        return len(documents)

    def storage_adapter_checks(self):
        """验证对象签名往返、危险路径拒绝和指标写入回查。

        Returns:
            S3 内容摘要、危险路径拒绝数及合成指标回读值。
        """
        bucket = "lisops-" + self.fixture_environment
        payload = {"bucket": bucket, "path": "synthetic/fixture.bin", "text": "synthetic-object"}
        status, stored = self.json_request("/internal/foundation/object", payload)
        digest = hashlib.sha256(b"synthetic-object").hexdigest()
        require(status == 200 and stored["data"]["sha256"] == digest, "S3_SIGNED_ROUNDTRIP_FAILED")
        paths = ("../forbidden", "synthetic/../forbidden", "synthetic//forbidden", "synthetic/%2e%2e/forbidden", "synthetic\\forbidden")
        for path in paths:
            status, _ = self.json_request("/internal/foundation/object", {**payload, "path": path})
            require(status == 400, "S3_PATH_TRAVERSAL_ACCEPTED")
        status, _ = self.json_request("/internal/foundation/metric", {"environment": self.fixture_environment, "measurement": 42})
        require(status == 200, "VM_JAVA_WRITE_QUERY_FAILED")
        self.wait_for(lambda: self._metric_value() == 42, 15)
        return {"s3Sha256": digest, "unsafePathsRejected": len(paths), "syntheticMetricReadback": 42,
                "objectResourcesRemovedByFinally": True}

    def publish_and_expect_one(self, event_id):
        """重复发布同一事件，等待数据库中只保留一条业务记录。

        Args:
            event_id: 本次双重发布共同使用的事件标识，用于断言数据库幂等。
        """
        for _ in range(2):
            status, _ = self.json_request("/internal/foundation/event", {"eventId": event_id, "payload": "synthetic"})
            require(status == 200, "MQ_CONFIRMED_PUBLISH_FAILED")
        self.wait_for(lambda: self.event_count(event_id) == 1, 15)

    def broker_adapter_checks(self):
        """验证重复消息、死信、消费者恢复及连接恢复后的幂等处理。

        Returns:
            重复消息、消费者重订阅、连接恢复及死信的证据。
        """
        self.publish_and_expect_one("event-" + self.run_id)
        status, _ = self.json_request("/internal/foundation/invalid-event", {"eventId": "bad-" + self.run_id, "payload": "synthetic"})
        require(status == 200, "MQ_BAD_FIXTURE_PUBLISH_FAILED")
        self.wait_for(lambda: self.dead_message_count() == 1, 10)
        _, cancelled = self.json_request("/internal/foundation/consumer/cancel", port=18084, method="POST")
        require(cancelled["data"]["registered"] is False, "MQ_CONSUMER_CANCEL_NOT_OBSERVABLE")
        self.wait_for(lambda: self.json_request("/internal/foundation/consumer/status", port=18084)[1]["data"]["registered"], 15)
        self.publish_and_expect_one("resubscribe-" + self.run_id)
        self.proxies["broker"].disconnect()
        started = time.monotonic()
        try:
            self.wait_for(lambda: not self.ready(18082) and not self.ready(18084), 15)
        finally:
            self.proxies["broker"].reconnect()
        self.wait_for(lambda: self.ready(18082) and self.ready(18084), 60)
        self.publish_and_expect_one("reconnected-" + self.run_id)
        elapsed = time.monotonic() - started
        require(elapsed <= 60, "MQ_OPERATIONAL_RECOVERY_EXCEEDED_BUDGET")
        time.sleep(2)
        require(self.dead_message_count() == 1, "MQ_INVALID_MESSAGE_HOT_REDELIVERY")
        return {"sameIdRows": 1, "cancelledConsumerResubscribed": True, "resubscribedSameIdRows": 1,
                "connectionRecoverySameIdRows": 1, "recoverySeconds": round(elapsed, 3), "deadLetterMessages": 1}

    def runtime_database_permissions(self):
        """以运行账户执行禁止的建表、改表和迁移历史修改，验证权限边界。

        Returns:
            建表、改表和篡改迁移历史均被运行账户拒绝的证据。
        """
        import psycopg
        statements = ("CREATE TABLE lisops.forbidden(id integer)",
                      "ALTER TABLE lisops.foundation_records ADD COLUMN forbidden integer",
                      "UPDATE lisops.flyway_schema_history SET description='forbidden'")
        with self.database(self.database_name, runtime=True) as connection:
            for statement in statements:
                try:
                    connection.execute(statement)
                except psycopg.errors.InsufficientPrivilege:
                    continue
                raise VerificationFailure("RUNTIME_ACCOUNT_EXCEEDED_PERMISSIONS")
        return {"createDenied": True, "alterDenied": True, "migrationHistoryMutationDenied": True}
