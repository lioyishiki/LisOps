"""配置、时序与对象存储协议检查：验证认证、版本及隔离夹具的重启持久性。"""

from __future__ import annotations

import json
import re
import socket
import time
import urllib.parse

from common import Context, digest, form, json_body, request


def nacos(ctx: Context) -> None:
    """检查 Nacos 认证和接口兼容性，并按模式准备、核对或清理隔离配置。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
    """
    service = "nacos"
    username = ctx.secret("NACOS_ADMIN_USERNAME")
    password = ctx.secret("NACOS_ADMIN_PASSWORD")
    headers = {"Content-Type": "application/x-www-form-urlencoded"}
    login_paths = ("/nacos/v1/auth/login", "/nacos/v3/auth/user/login")

    def login() -> str | None:
        """提交登录请求，读取用于后续认证检查的响应。

        Returns:
            成功登录取得的访问令牌；所有兼容接口缺失或认证失败时为 None。
        """
        for path in login_paths:
            status, body = request(ctx.url(service, path), method="POST", headers=headers,
                                   data=form({"username": username, "password": password}))
            if status == 404:
                continue
            if status != 200:
                return None
            document = json_body(body)
            nested = document.get("data")
            return document.get("accessToken") or (nested.get("accessToken")
                                                    if isinstance(nested, dict) else None)
        return None

    token = login()
    if not token and ctx.mode == "prepare":
        initialized = False
        for path in ("/nacos/v1/auth/users/admin", "/nacos/v3/auth/user/admin"):
            status, _ = request(ctx.url(service, path), method="POST", headers=headers,
                                data=form({"password": password}))
            if status == 404:
                continue
            initialized = status == 200
            break
        ctx.check(service, "first_admin_initialization", initialized,
                  response_recorded=False)
        token = login()
    ctx.check(service, "authenticated_login", bool(token))
    auth = {"accessToken": token}
    state_paths = ("/nacos/v1/console/server/state", "/nacos/v3/admin/core/state")
    version = None
    for path in state_paths:
        status, body = request(ctx.url(service, path) + "?" + urllib.parse.urlencode(auth))
        if status == 404:
            continue
        if status == 200:
            document = json_body(body)
            nested = document.get("data")
            version = document.get("version") or (nested.get("version")
                                                   if isinstance(nested, dict) else None)
        break
    expected_version = ctx.expected_version(service)
    ctx.check(service, "server_version", version == expected_version,
              expected=expected_version, actual=version)
    console_status, _ = request(ctx.url("nacos_console", "/"))
    ctx.check(service, "console_http", console_status == 200, http_status=console_status)
    with socket.create_connection(("127.0.0.1", ctx.port("nacos_grpc")), timeout=8):
        ctx.check(service, "client_grpc_port", True, api_to_grpc_offset=
                  ctx.port("nacos_grpc") - ctx.port(service))
    ctx.check(service, "client_grpc_offset", ctx.port("nacos_grpc") - ctx.port(service) == 1000)
    if ctx.mode == "probe":
        return

    data_id = "lisops-check-" + ctx.token
    group = "LISOPS_CHECK"
    arguments = {"dataId": data_id, "group": group}
    config_path = "/nacos/v1/cs/configs"
    # 先通过读取请求探测兼容接口，不在版本探测时写入配置。
    status, _ = request(ctx.url(service, config_path) + "?" +
                        urllib.parse.urlencode(arguments | auth))
    if status == 404:
        # 配置不存在也会返回 404，须结合错误体区分路由缺失。
        _, missing_body = request(ctx.url(service, config_path) + "?" +
                                  urllib.parse.urlencode(arguments | auth))
        if b"config data not exist" not in missing_body.lower():
            status2, body2 = request(ctx.url(service, "/nacos/v3/admin/cs/config") + "?" +
                                     urllib.parse.urlencode(arguments | auth))
            if status2 != 404 or b'"code"' in body2:
                config_path = "/nacos/v3/admin/cs/config"
    if config_path.endswith("/config"):
        # v3 管理接口调整了 v1 的分组和租户参数名称，调用时需按接口版本映射。
        arguments = {"dataId": data_id, "groupName": group, "namespaceId": "public"}

    def config_call(method: str = "GET", values=None, credentials=auth):
        """按探测出的接口版本转换参数并发送配置请求。

        Args:
            method: 当前 HTTP 请求使用的方法名称。
            values: 需要叠加到本次配置请求的字段；未指定时只使用夹具身份。
            credentials: 当前请求使用的认证字段；传入空字典用于匿名拒绝检查。

        Returns:
            选定 Nacos 配置接口的 HTTP 状态码与响应字节二元组。
        """
        values = arguments | (values or {}) | credentials
        target = ctx.url(service, config_path)
        if method in ("GET", "DELETE"):
            return request(target + "?" + urllib.parse.urlencode(values), method=method)
        return request(target, method=method, headers=headers, data=form(values))

    def configuration_value(body: bytes) -> bytes:
        """从不同版本接口响应中提取配置值。

        Args:
            body: 当前 Nacos 版本配置读取接口返回的字节。

        Returns:
            归一化后的配置内容字节；v1 原样返回正文，v3 从 data 提取内容。
        """
        if config_path.endswith("/configs"):
            return body
        data = json_body(body).get("data")
        if isinstance(data, dict):
            return str(data.get("content", "")).encode()
        return str(data or "").encode()

    if ctx.mode == "cleanup":
        status, _ = config_call("DELETE")
        ctx.check(service, "delete_configuration", status == 200, http_status=status)
        status, body = config_call()
        missing = status == 404
        if status == 200 and config_path.endswith("/config"):
            missing = json_body(body).get("data") is None
        ctx.check(service, "fixture_removed", missing)
        return

    if ctx.mode == "prepare":
        status, body = config_call()
        absent = status == 404 or (config_path.endswith("/config") and
                                   json_body(body).get("data") is None)
        ctx.check(service, "fixture_does_not_preexist", absent)
        for name, credentials in (("unauthenticated_rejected", {}),
                                  ("invalid_token_rejected", {"accessToken": "invalid-" + ctx.token})):
            status, body = config_call(credentials=credentials)
            rejected = status in (401, 403)
            if status == 200 and body.startswith(b"{"):
                rejected = json_body(body).get("code") in (401, 403)
            ctx.check(service, name, rejected, http_status=status)
        status, body = config_call("POST", {"content": ctx.payload.decode(), "type": "text"})
        accepted = status == 200
        if body.startswith(b"{"):
            accepted = accepted and json_body(body).get("code", 0) in (0, 200)
        ctx.check(service, "publish_configuration", accepted, http_status=status)
        ctx.mark_prepared(service, data_id=data_id, group=group, payload_sha256=digest(ctx.payload))
    else:
        ctx.require_prepared(service)
    status, body = config_call()
    actual = configuration_value(body) if status == 200 else b""
    ctx.check(service, "restart_value" if ctx.mode != "prepare" else "write_read_value",
              status == 200 and actual == ctx.payload, http_status=status, sha256=digest(actual))


def victoriametrics(ctx: Context) -> None:
    """检查 VictoriaMetrics 版本和保留策略，验证历史合成样本可查询及持久化。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。
    """
    service = "victoriametrics"
    status, _ = request(ctx.url(service, "/health"))
    ctx.check(service, "health", status == 200, http_status=status)
    status, metrics = request(ctx.url(service, "/metrics"))
    short_version = re.search(rb'^vm_app_version\{[^\n]*short_version="v([^"\n]+)"', metrics, re.MULTILINE)
    actual_version = short_version.group(1).decode() if short_version else None
    expected_version = ctx.expected_version(service)
    ctx.check(service, "server_version", status == 200 and actual_version == expected_version,
              expected=expected_version, actual=actual_version)
    if ctx.mode == "probe":
        return
    status, flags = request(ctx.url(service, "/flags"))
    expected = str(ctx.endpoints.get("retention_period", ctx.expected_version(service, "retentionPeriod")))
    actual_match = re.search(rb'-retentionPeriod(?:=|\s+)"?([^"\s<]+)', flags)
    actual = actual_match.group(1).decode() if actual_match else None
    ctx.check(service, "retention_period", status == 200 and actual == expected,
              expected=expected, actual=actual)
    selector = 'lisops_infrastructure_fixture{run="' + ctx.token + '"}'
    if ctx.mode == "cleanup":
        # 保留可识别的历史合成样本，不为清理夹具开放无范围限制的删除接口。
        ctx.check(service, "fixture_series_identified", True, selector=selector,
                  cleanup_policy="retained_with_unique_run_label")
        return
    fixture = ctx.fixture(service)
    if ctx.mode == "prepare":
        # 服务查询对接近当前时刻的样本有可见性延迟；使用一分钟前的固定合成样本，
        # 避免改动服务配置或将延迟误判为持久化丢失。
        timestamp_ms = time.time_ns() // 1_000_000 - 60_000
        line = f"{selector} 42 {timestamp_ms}\n".encode()
        status, _ = request(ctx.url(service, "/api/v1/import/prometheus"), method="POST",
                            data=line, headers={"Content-Type": "text/plain"})
        ctx.check(service, "write_sample", status in (200, 204), http_status=status)
        ctx.mark_prepared(service, timestamp_ms=timestamp_ms, selector=selector, value_sha256=digest("42"),
                          synthetic_sample_age_seconds=60)
        status, body = request(ctx.url(service, "/api/v1/query") + "?" +
                               urllib.parse.urlencode({"query": "sum(("}))
        ctx.check(service, "invalid_promql_rejected", status in (400, 422) and
                  json_body(body).get("status") == "error", http_status=status)
    else:
        ctx.require_prepared(service)
    result = []

    def found() -> bool:
        """查询本轮时序并比较返回样本的时间戳和值。

        Returns:
            本次时间序列恰有一个样本且值为 42 时为 True。
        """
        nonlocal result
        status, body = request(ctx.url(service, "/api/v1/query") + "?" +
                              urllib.parse.urlencode({"query": selector,
                                                      "time": fixture["timestamp_ms"] / 1000,
                                                      "nocache": 1}))
        if status != 200:
            return False
        result = json_body(body).get("data", {}).get("result", [])
        return len(result) == 1 and result[0].get("value", [None, None])[1] == "42"

    ctx.check(service, "restart_value" if ctx.mode != "prepare" else "write_read_value",
              ctx.wait_until(found, timeout=15), series=len(result), value_sha256=digest("42"))


def minio(ctx: Context) -> None:
    """用签名 S3 协议检查 MinIO 认证、版本和隔离对象的持久性。

    Args:
        ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。

    Raises:
        ClientError: 除预期不存在或签名拒绝之外的 S3 操作失败。
    """
    import boto3
    from botocore.config import Config
    from botocore.exceptions import ClientError

    service = "minio"
    status, _ = request(ctx.url(service, "/minio/health/ready"))
    ctx.check(service, "ready", status == 200, http_status=status)
    status, _ = request(ctx.url("minio_console", "/"))
    ctx.check(service, "console_http", status == 200, http_status=status)
    if ctx.mode == "probe":
        return
    args = dict(service_name="s3", endpoint_url=ctx.url(service),
                aws_access_key_id=ctx.secret("MINIO_ROOT_USER"),
                aws_secret_access_key=ctx.secret("MINIO_ROOT_PASSWORD"),
                region_name="us-east-1", config=Config(signature_version="s3v4",
                    connect_timeout=8, read_timeout=15, retries={"max_attempts": 0},
                    s3={"addressing_style": "path"}, proxies={}))
    client = boto3.client(**args)
    bucket = "lisops-check-" + ctx.token
    key = "integrity.bin"
    try:
        if ctx.mode == "cleanup":
            try:
                client.delete_object(Bucket=bucket, Key=key)
                client.delete_bucket(Bucket=bucket)
            except ClientError as error:
                if error.response.get("Error", {}).get("Code") not in ("NoSuchBucket", "404"):
                    raise
            missing = False
            try:
                client.head_bucket(Bucket=bucket)
            except ClientError as error:
                missing = error.response.get("ResponseMetadata", {}).get("HTTPStatusCode") == 404
            ctx.check(service, "fixture_removed", missing)
            return
        if ctx.mode == "prepare":
            preexisting = True
            try:
                client.head_bucket(Bucket=bucket)
            except ClientError as error:
                if error.response.get("ResponseMetadata", {}).get("HTTPStatusCode") == 404:
                    preexisting = False
                else:
                    raise
            ctx.check(service, "fixture_does_not_preexist", not preexisting)
            client.create_bucket(Bucket=bucket)
            client.put_object(Bucket=bucket, Key=key, Body=ctx.payload, ContentType="application/octet-stream")
            bad = boto3.client(**(args | {"aws_secret_access_key": "invalid-" + ctx.token}))
            try:
                rejected = False
                try:
                    bad.get_object(Bucket=bucket, Key=key)
                except ClientError as error:
                    rejected = error.response.get("ResponseMetadata", {}).get("HTTPStatusCode") == 403
                ctx.check(service, "invalid_signature_rejected", rejected)
            finally:
                bad.close()
            status, _ = request(ctx.url(service, f"/{bucket}/{key}"))
            ctx.check(service, "anonymous_read_rejected", status == 403, http_status=status)
            ctx.mark_prepared(service, bucket=bucket, object_key=key, payload_sha256=digest(ctx.payload))
        else:
            ctx.require_prepared(service)
        response = client.get_object(Bucket=bucket, Key=key)
        with response["Body"] as stream:
            actual = stream.read()
        ctx.check(service, "restart_value" if ctx.mode != "prepare" else "signed_integrity",
                  actual == ctx.payload, sha256=digest(actual), bytes=len(actual))
    finally:
        client.close()
