"""仅删除本次自有测试资源，并独立盘点清理后的残留。"""
from __future__ import annotations

import base64
import json
import socket
import urllib.parse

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


class ResourceChecks:
    """清理本次创建的测试资源，并独立盘点确认不影响既有容器与卷。"""

    def infrastructure_signature(self):
        """记录目标 Compose 容器标识和挂载，用于检查复用基础设施没有被替换。

        Returns:
            现有容器身份到其挂载集合的映射，用于清理前后比较。
        """
        references = self.compose("ps", "--all", "--quiet").splitlines()
        signature = {}
        for reference in references:
            selected = self.docker("inspect", "--format", '{{json .Id}}|{{json .Mounts}}', reference)
            identity, mounts = selected.split("|", 1)
            signature[json.loads(identity)] = sorted(mount.get("Name", mount.get("Source"))
                                                     for mount in json.loads(mounts))
        return signature

    def broker_admin(self, method, resource):
        """使用运行时凭据调用 RabbitMQ 管理端点，不把认证值写入报告。

        Args:
            method: 当前 HTTP 请求使用的方法名称。
            resource: 附加到 RabbitMQ 管理 API 根地址后的资源路径。

        Returns:
            HTTP 状态码和未经 JSON 解码的响应字节二元组。
        """
        credentials = self.environment["RABBITMQ_DEFAULT_USER"] + ":" + self.environment["RABBITMQ_DEFAULT_PASS"]
        authorization = "Basic " + base64.b64encode(credentials.encode()).decode()
        return self.http("http://127.0.0.1:15672/api/" + resource,
                         headers={"Authorization": authorization}, method=method)

    def remove_broker_fixtures(self):
        """只删除本次环境命名的主队列、死信队列与交换器，并重新查询确认不存在。

        Returns:
            本次登记的 RabbitMQ 夹具删除情况与剩余资源数量。
        """
        vhost = urllib.parse.quote(self.environment["RABBITMQ_DEFAULT_VHOST"], safe="")
        topology = "lisops." + self.fixture_environment + ".foundation"
        resources = [f"{kind}/{vhost}/{topology}{suffix}" for kind in ("queues", "exchanges")
                     for suffix in ("", ".dead")]
        for resource in resources:
            status, _ = self.broker_admin("GET", resource)
            require(status in (200, 404), "MQ_CLEANUP_INVENTORY_FAILED")
            if status == 200:
                status, _ = self.broker_admin("DELETE", resource)
                require(status == 204, "MQ_FIXTURE_DELETE_FAILED")
            status, _ = self.broker_admin("GET", resource)
            require(status == 404, "MQ_FIXTURE_REMAINED_AFTER_DELETE")
        return {"queuesRemaining": 0, "exchangesRemaining": 0, "resourcesInspected": len(resources)}

    def remove_database_fixtures(self):
        """只删除本次登记的数据库和角色，并查询系统目录确认无残留。

        Returns:
            本次登记数据库和角色的删除情况与剩余数量。
        """
        from psycopg import sql
        with self.database() as administration:
            # 删除对象来自本次显式登记集合，并以 SQL 标识符编码，不按全库前缀模糊删除。
            for name in sorted(self.created_databases):
                administration.execute(sql.SQL("DROP DATABASE IF EXISTS {} WITH (FORCE)").format(sql.Identifier(name)))
            for name in sorted(self.created_roles):
                administration.execute(sql.SQL("DROP ROLE IF EXISTS {}").format(sql.Identifier(name)))
            databases = administration.execute("SELECT datname FROM pg_database WHERE datname = ANY(%s)",
                                                 (list(self.created_databases),)).fetchall()
            roles = administration.execute("SELECT rolname FROM pg_roles WHERE rolname = ANY(%s)",
                                            (list(self.created_roles),)).fetchall()
        require(not databases and not roles, "DATABASE_FIXTURE_RESIDUE_DETECTED")
        return {"databasesRemoved": len(self.created_databases), "rolesRemoved": len(self.created_roles),
                "databasesRemaining": len(databases), "rolesRemaining": len(roles)}

    def remove_redis_fixtures(self):
        """按本次及隔离对照环境命名空间删除 Redis 键，并确认目标键均已清除。

        Returns:
            本次隔离键的删除情况与剩余数量。
        """
        import redis
        cache = redis.Redis(host="127.0.0.1", port=16379, password=self.environment["REDIS_PASSWORD"], socket_timeout=2)
        patterns = ["lisops:" + environment + ":*" for environment in
                    (self.fixture_environment, self.fixture_environment + "-other")]
        removed = 0
        try:
            for pattern in patterns:
                keys = list(cache.scan_iter(match=pattern))
                if keys:
                    removed += cache.delete(*keys)
            remaining = sum(len(list(cache.scan_iter(match=pattern))) for pattern in patterns)
            require(remaining == 0, "REDIS_FIXTURE_RESIDUE_DETECTED")
            return {"keysRemoved": removed, "keysRemaining": remaining}
        finally:
            cache.close()

    def remove_object_fixtures(self):
        """只清空并删除本次专属对象桶，再检查桶确实不存在。

        Returns:
            本次隔离对象的删除情况与剩余数量。
        """
        import boto3
        from botocore.exceptions import ClientError
        storage = boto3.client("s3", endpoint_url="http://127.0.0.1:19000",
            aws_access_key_id=self.environment["MINIO_ROOT_USER"],
            aws_secret_access_key=self.environment["MINIO_ROOT_PASSWORD"], region_name="us-east-1")
        bucket = "lisops-" + self.fixture_environment
        try:
            try:
                storage.head_bucket(Bucket=bucket)
            except ClientError as failure:
                require(failure.response["ResponseMetadata"]["HTTPStatusCode"] == 404, "S3_CLEANUP_INVENTORY_FAILED")
            else:
                for page in storage.get_paginator("list_objects_v2").paginate(Bucket=bucket):
                    for entry in page.get("Contents", []):
                        storage.delete_object(Bucket=bucket, Key=entry["Key"])
                storage.delete_bucket(Bucket=bucket)
            try:
                storage.head_bucket(Bucket=bucket)
            except ClientError as failure:
                require(failure.response["ResponseMetadata"]["HTTPStatusCode"] == 404, "S3_CLEANUP_INVENTORY_FAILED")
            else:
                raise VerificationFailure("S3_FIXTURE_BUCKET_REMAINED")
            return {"bucketsRemaining": 0, "objectsRemaining": 0}
        finally:
            storage.close()

    def nacos_instances(self, role):
        """带运行时认证查询本次环境的角色实例，验证查询结果结构。

        Args:
            role: 在本次精确环境和分组中查询的服务角色名称。

        Returns:
            Nacos 返回的该角色实例记录列表。
        """
        query = urllib.parse.urlencode({"serviceName": "lisops-" + self.fixture_environment + "-" + role,
                                       "groupName": "LISOPS", "accessToken": self.nacos_token})
        status, encoded = self.http("http://127.0.0.1:18848/nacos/v3/client/ns/instance/list?" + query)
        require(status == 200, "NACOS_FINAL_INVENTORY_FAILED")
        response = json.loads(encoded)
        require(response.get("code") == 0 and isinstance(response.get("data"), list), "NACOS_FINAL_INVENTORY_INVALID")
        return response["data"]

    def cleanup(self):
        """停止自有进程与代理、清除登记资源并复查残留；复用模式保留原容器和卷。

        Returns:
            本次资源清理、原基础设施保留和无残留的最终证据。
        """
        proxy_list = list(self.proxies.values())
        self.stop_processes()
        self.close_proxies()
        process_remaining = sum(entry["process"].poll() is None for entry in self.process_history)
        require(process_remaining == 0, "FIXTURE_PROCESS_REMAINED")
        for proxy in proxy_list:
            require(not proxy.thread.is_alive(), "FAULT_PROXY_THREAD_REMAINED")
            with socket.socket() as probe:
                probe.settimeout(.25)
                require(probe.connect_ex(("127.0.0.1", proxy.listen_port)) != 0, "FAULT_PROXY_PORT_REMAINED")
        broker = self.remove_broker_fixtures()
        database = self.remove_database_fixtures()
        cache = self.remove_redis_fixtures()
        objects = self.remove_object_fixtures()
        roles = ("api-gateway", "control-plane", "agent-gateway", "task-worker")
        self.wait_for(lambda: all(not self.nacos_instances(role) for role in roles), 60)
        # 复用模式只验证原容器与卷未变；仅自建隔离环境允许继续执行 Compose 重置。
        if self.existing:
            require(self.infrastructure_signature() == self.infrastructure_before, "EXISTING_CONTAINER_OR_VOLUME_CHANGED")
        else:
            self.ownership()
            self.reset()
            self.no_residue()
        self.cleanup_complete = True
        report = {"status": "PASS", "fixtureProcessesRemaining": process_remaining,
                  "proxyThreadsRemaining": 0, "proxyListenersRemaining": 0,
                  "database": database, "broker": broker, "redis": cache, "objects": objects,
                  "nacosInstancesRemaining": 0, "originalContainersAndVolumesRetained": bool(self.existing),
                  "retainedVictoriaMetricsFixtureEnvironment": self.fixture_environment}
        write_json(self.report_dir / "cleanup-report.json", report)
        return report
