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
        credentials = grpc.ssl_server_credentials(
            ((configuration.private_key.read_bytes(), configuration.certificate.read_bytes()),),
            root_certificates=configuration.client_ca.read_bytes(), require_client_auth=True)
        bound_port = server.add_secure_port(address, credentials)
    if bound_port != configuration.port:
        raise RuntimeError("LISOPS_AI_PORT: unable to bind configured port")
    return server, service


async def runtime_response(reader, writer, service) -> None:
    try:
        request_line = await asyncio.wait_for(reader.readline(), 1)
        path = request_line.decode("ascii", errors="replace").split(" ")[1]
        writer.write(runtime_http_response(path, service))
        await writer.drain()
    except (TimeoutError, ConnectionError, IndexError):
        pass
    finally:
        writer.close()
        await writer.wait_closed()


def runtime_http_response(path, service) -> bytes:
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
    configuration = configuration_from_environment()
    server, service = build_server(configuration)
    runtime_port = int(os.environ.get("LISOPS_AI_RUNTIME_PORT", "50052"))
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
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    try:
        asyncio.run(serve())
    except (ValueError, OSError):
        raise SystemExit("AI configuration or bind failed; check required fields and ports") from None


if __name__ == "__main__":
    main()
