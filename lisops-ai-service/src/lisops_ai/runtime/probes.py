"""本机运行探测端口，提供健康、就绪、指标与仅测试可用的运行查询。"""
import asyncio
import json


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
