"""使用 Starlette 暴露本机健康、就绪和标准指标端点。"""
from prometheus_client.exposition import CONTENT_TYPE_PLAIN_0_0_4
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from lisops_ai.observability.telemetry import RpcTelemetry
from lisops_ai.rpc.diagnostic_service import DiagnosticService


def runtime_app(service: DiagnosticService, telemetry: RpcTelemetry) -> Starlette:
    """装配运行路由，测试观测入口仅在显式 test 模式注册。"""
    async def health(request: Request) -> Response:
        """按诊断容量报告就绪；存活探测反映当前运行进程。"""
        if request.url.path == "/readyz" and not service.can_accept_run():
            return JSONResponse({"status": "DOWN"}, status_code=503)
        return JSONResponse({"status": "UP", "capability": "SYNTHETIC_ONLY"})

    async def metrics(request: Request) -> Response:
        """导出隔离注册表，格式与转义由 Prometheus 官方客户端负责。"""
        return Response(telemetry.prometheus(),
                        headers={"content-type": CONTENT_TYPE_PLAIN_0_0_4})

    async def active_runs(request: Request) -> Response:
        """提供测试取消与清理观测，不返回业务请求或秘密。"""
        return JSONResponse({"active": len(service.active), "cancelled": service.cancelled_count})

    async def not_found(request: Request, exception) -> Response:
        """保持运行端口未知路径的稳定错误信封。"""
        return JSONResponse({"code": "NOT_FOUND"}, status_code=404)

    routes = [Route("/livez", health), Route("/readyz", health), Route("/metrics", metrics)]
    if service.profile == "test":
        routes.append(Route("/__test/active", active_runs))
    return Starlette(routes=routes, exception_handlers={404: not_found})
