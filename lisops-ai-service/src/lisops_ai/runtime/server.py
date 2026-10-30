"""AI 服务启动入口，同时管理 gRPC 与本机健康指标端口。"""
import asyncio
import os
import socket
from contextlib import ExitStack

import grpc
import uvicorn

from lisops.ai.v1.diagnosis_pb2_grpc import add_DiagnosisServiceServicer_to_server
from lisops_ai.configuration import ServerConfiguration, configuration_from_environment
from lisops_ai.protocol_fingerprint import verified_source_sha256
from lisops_ai.rpc.diagnostic_service import DiagnosticService
from lisops_ai.rpc.interceptor import RpcBoundaryInterceptor
from lisops_ai.runtime.probes import runtime_app
from lisops_ai.observability.telemetry import RpcTelemetry, configure_logging


def build_server(configuration: ServerConfiguration):
    """核对配置与协议指纹，注册异步 gRPC 服务，并按模式绑定回环明文或生产双向 TLS。

    Args:
        configuration: 已经构造的 AI 服务启动配置，包含监听、运行模式和 TLS 文件路径。

    Returns:
        尚未启动的 grpc.aio.Server、DiagnosticService 与 RpcTelemetry 三元组。

    Raises:
        ValueError: 启动配置违反运行模式、监听或 TLS 约束。
        RuntimeError: 协议指纹不匹配，或 gRPC 未绑定到指定端口。
        OSError: 证书、私钥或客户端 CA 文件无法读取。
    """
    configuration.validate()
    verified_source_sha256()
    with ExitStack() as pending_cleanup:
        telemetry = RpcTelemetry(configuration.environment)
        pending_cleanup.callback(telemetry.close)
        allowed_client = configuration.allowed_client if configuration.profile == "production" else None
        server = grpc.aio.server(interceptors=[RpcBoundaryInterceptor(telemetry, allowed_client)], options=(
            ("grpc.max_receive_message_length", 65536),
            ("grpc.max_send_message_length", 262144),
        ), maximum_concurrent_rpcs=64)
        service = DiagnosticService(configuration.profile)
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
        pending_cleanup.pop_all()
        return server, service, telemetry


async def serve() -> None:
    """启动 gRPC 和回环运行探测端口，退出时关闭监听并等待服务释放。

    Raises:
        ValueError: 环境配置或运行探测端口不是有效值。
        OSError: 运行探测监听绑定或 TLS 文件读取失败。
        RuntimeError: 协议指纹或 gRPC 绑定检查失败。
    """
    configuration = configuration_from_environment()
    runtime_port = int(os.environ.get("LISOPS_AI_RUNTIME_PORT", "50052"))
    server, service, telemetry = build_server(configuration)
    try:
        # 先绑定回环端口；HTTP 协议、连接和有界退出由 Uvicorn 管理。
        runtime = uvicorn.Server(uvicorn.Config(
            runtime_app(service, telemetry), host="127.0.0.1", port=runtime_port, log_config=None,
            access_log=False, server_header=False, proxy_headers=False, http="h11", ws="none",
            timeout_keep_alive=1, timeout_graceful_shutdown=1,
            limit_concurrency=64, h11_max_incomplete_event_size=65536))
        with socket.create_server(("127.0.0.1", runtime_port), backlog=64) as listener:
            await _serve_transports(server, runtime, listener, telemetry)
    finally:
        await server.stop(1)
        telemetry.close()


async def _serve_transports(server: grpc.aio.Server, runtime: uvicorn.Server,
                            listener: socket.socket, telemetry: RpcTelemetry) -> None:
    """任一传输结束后关闭另一个，避免探测端口或 gRPC 留在后台。

    Args:
        server: 已装配服务和安全配置、尚未启动的异步 gRPC 服务。
        runtime: 已配置 Starlette 应用与有界退出策略的 Uvicorn 服务。
        listener: 调用方已绑定且负责最终关闭的回环 HTTP 监听套接字。
        telemetry: 当前服务实例拥有的遥测资源，用于输出启动事件。

    Raises:
        asyncio.CancelledError: 调用方取消组合传输，关闭运行监听与后台等待后继续传播。
        OSError: 传输启动或监听发生操作系统错误。
    """
    await server.start()
    runtime_task = asyncio.create_task(runtime.serve(sockets=[listener]))
    rpc_task = asyncio.create_task(server.wait_for_termination())
    telemetry.log_startup()
    try:
        completed, _ = await asyncio.wait({runtime_task, rpc_task}, return_when=asyncio.FIRST_COMPLETED)
        for task in completed:
            await task
    finally:
        runtime.should_exit = True
        rpc_task.cancel()
        await asyncio.gather(rpc_task, return_exceptions=True)
        await runtime_task


def main() -> None:
    """AI 服务进程入口，配置日志并将配置或绑定失败转换为脱敏退出信息。

    Raises:
        SystemExit: 配置值或操作系统相关启动错误发生时，以固定说明结束进程。
    """
    configure_logging()
    try:
        asyncio.run(serve())
    except (ValueError, OSError):
        raise SystemExit("AI configuration or bind failed; check required fields and ports") from None


if __name__ == "__main__":
    main()
