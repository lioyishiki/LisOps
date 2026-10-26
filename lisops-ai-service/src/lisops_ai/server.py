"""AI 服务启动入口，同时管理 gRPC 与本机健康指标端口。"""
import asyncio
import json
import logging
import os

import grpc

from lisops.ai.v1.diagnosis_pb2_grpc import add_DiagnosisServiceServicer_to_server
from lisops_ai.configuration import configuration_from_environment
from lisops_ai.diagnostic_service import DiagnosticService
from lisops_ai.telemetry import RpcTelemetry
from lisops_ai.protocol_fingerprint import verified_source_sha256


def build_server(configuration):
    """核对配置与协议指纹，注册异步 gRPC 服务，并按模式绑定回环明文或生产双向 TLS。

    Args:
        configuration: 已经构造的 AI 服务启动配置，包含监听、运行模式和 TLS 文件路径。

    Returns:
        尚未启动的 grpc.aio.Server 与对应 DiagnosticService 二元组。

    Raises:
        ValueError: 启动配置违反运行模式、监听或 TLS 约束。
        RuntimeError: 协议指纹不匹配，或 gRPC 未绑定到指定端口。
        OSError: 证书、私钥或客户端 CA 文件无法读取。
    """
    configuration.validate()
    verified_source_sha256()
    server = grpc.aio.server(options=(
        ("grpc.max_receive_message_length", 65536),
        ("grpc.max_send_message_length", 262144),
    ), maximum_concurrent_rpcs=64)
    telemetry = RpcTelemetry(configuration.environment)
    allowed_client = configuration.allowed_client if configuration.profile == "production" else None
    service = DiagnosticService(configuration.profile, telemetry, allowed_client)
    add_DiagnosisServiceServicer_to_server(service, server)
    host = f"[{configuration.host}]" if ":" in configuration.host else configuration.host
    address = f"{host}:{configuration.port}"
    if configuration.profile in {"local", "test"}:
        bound_port = server.add_insecure_port(address)
    else:
        # 生产链路要求客户端证书；业务入口还会核验调用方的工作负载名称。
        credentials = grpc.ssl_server_credentials(
            ((configuration.private_key.read_bytes(), configuration.certificate.read_bytes()),),
            root_certificates=configuration.client_ca.read_bytes(), require_client_auth=True)
        bound_port = server.add_secure_port(address, credentials)
    if bound_port != configuration.port:
        raise RuntimeError("LISOPS_AI_PORT: unable to bind configured port")
    return server, service


async def runtime_response(reader, writer, service) -> None:
    """限时读取本机运行探测请求，发送响应后始终关闭连接。

    Args:
        reader: 读取当前连接字节流的异步 StreamReader。
        writer: 发送当前连接字节流并负责关闭连接的异步 StreamWriter。
        service: 提供就绪状态和遥测内容的 DiagnosticService。
    """
    try:
        request_line = await asyncio.wait_for(reader.readline(), 1)
        path = request_line.decode("ascii", errors="replace").split(" ")[1]
        writer.write(runtime_http_response(path, service))
        await writer.drain()
    except (TimeoutError, ConnectionError, IndexError):
        # 探测连接已失效或请求行不完整，直接结束连接，不将其当作业务请求执行。
        pass
    finally:
        writer.close()
        await writer.wait_closed()


def runtime_http_response(path, service) -> bytes:
    """生成本机健康、就绪与指标响应，测试运行观测入口只在测试模式可用。

    Args:
        path: 本机运行探测请求的路径，例如 /livez、/readyz 或 /metrics。
        service: 提供运行模式、活动数、容量及指标的 DiagnosticService。

    Returns:
        带 HTTP 状态行、内容头和响应体的完整字节串。
    """
    content_type, status = "application/json", "200 OK"
    if path == "/metrics":
        body, content_type = service.telemetry.prometheus().encode(), "text/plain; version=0.0.4"
    elif path == "/readyz" and not service.can_accept_run():
        status, body = "503 Service Unavailable", b'{"status":"DOWN"}'
    elif path in {"/livez", "/readyz"}:
        body = b'{"status":"UP","capability":"SYNTHETIC_ONLY"}'
    elif path == "/__test/active" and service.profile == "test":
        body = json.dumps({"active": len(service.active), "cancelled": service.cancelled_count}).encode()
    else:
        status, body = "404 Not Found", b'{"code":"NOT_FOUND"}'
    headers = f"HTTP/1.1 {status}\r\nContent-Type: {content_type}\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n"
    return headers.encode() + body


async def serve() -> None:
    """启动 gRPC 和回环运行探测端口，退出时关闭监听并等待服务释放。

    Raises:
        ValueError: 环境配置或运行探测端口不是有效值。
        OSError: 运行探测监听绑定或 TLS 文件读取失败。
        RuntimeError: 协议指纹或 gRPC 绑定检查失败。
    """
    configuration = configuration_from_environment()
    server, service = build_server(configuration)
    runtime_port = int(os.environ.get("LISOPS_AI_RUNTIME_PORT", "50052"))
    # 健康与指标端口只监听回环地址，外部诊断请求仍必须走 gRPC 身份边界。
    runtime = await asyncio.start_server(
        lambda reader, writer: runtime_response(reader, writer, service), "127.0.0.1", runtime_port)
    try:
        await server.start()
        service.telemetry.log_startup()
        async with runtime:
            await server.wait_for_termination()
    finally:
        runtime.close()
        await runtime.wait_closed()
        await server.stop(1)


def main() -> None:
    """AI 服务进程入口，配置日志并将配置或绑定失败转换为脱敏退出信息。

    Raises:
        SystemExit: 配置值或操作系统相关启动错误发生时，以固定说明结束进程。
    """
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    try:
        asyncio.run(serve())
    except (ValueError, OSError):
        raise SystemExit("AI configuration or bind failed; check required fields and ports") from None


if __name__ == "__main__":
    main()
