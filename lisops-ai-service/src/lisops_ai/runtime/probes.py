"""使用 Starlette 暴露本机健康、就绪和标准指标端点。"""
from prometheus_client.exposition import CONTENT_TYPE_PLAIN_0_0_4
from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse, Response
from starlette.routing import Route

from lisops_ai.observability.telemetry import RpcTelemetry
from lisops_ai.rpc.diagnostic_service import DiagnosticService


def runtime_app(service: DiagnosticService, telemetry: RpcTelemetry) -> Starlette:
    """装配运行路由，测试观测入口仅在显式 test 模式注册。

    Args:
        service: 提供运行模式、容量与测试运行状态的诊断服务。
        telemetry: 当前服务实例拥有的统一指标注册表和编码出口。

    Returns:
        仅注册健康、就绪、指标及允许的测试观测路由的 Starlette 应用。
    """
    async def health(request: Request) -> Response:
        """按诊断容量报告就绪；存活探测反映当前运行进程。

        Args:
            request: 用于区分存活与就绪路径的当前 HTTP 请求。

        Returns:
            存活或可接收诊断时的 UP 响应，或容量耗尽时的 503 DOWN 响应。
        """
        if request.url.path == "/readyz" and not service.can_accept_run():
            return JSONResponse({"status": "DOWN"}, status_code=503)
        return JSONResponse({"status": "UP", "capability": "SYNTHETIC_ONLY"})

    async def metrics(request: Request) -> Response:
        """导出隔离注册表，格式与转义由 Prometheus 官方客户端负责。

        Args:
            request: Starlette 传入的当前请求；指标不读取请求携带的身份或参数。

        Returns:
            保持既有媒体格式的 Prometheus 文本响应。
        """
        return Response(telemetry.prometheus(),
                        headers={"content-type": CONTENT_TYPE_PLAIN_0_0_4})

    async def active_runs(request: Request) -> Response:
        """提供测试取消与清理观测，不返回业务请求或秘密。

        Args:
            request: Starlette 传入的当前测试探测请求，不读取其身份或参数。

        Returns:
            仅包含当前活动任务数与累计捕获取消次数的 JSON 响应。
        """
        return JSONResponse({"active": len(service.active), "cancelled": service.cancelled_count})

    async def not_found(request: Request, exception) -> Response:
        """保持运行端口未知路径的稳定错误信封。

        Args:
            request: 未匹配运行路由的当前 HTTP 请求。
            exception: Starlette 产生的未找到异常，不将内部异常内容写入响应。

        Returns:
            状态为 404 且仅包含固定 NOT_FOUND 错误码的 JSON 响应。
        """
        return JSONResponse({"code": "NOT_FOUND"}, status_code=404)

    routes = [Route("/livez", health), Route("/readyz", health), Route("/metrics", metrics)]
    if service.profile == "test":
        routes.append(Route("/__test/active", active_runs))
    return Starlette(routes=routes, exception_handlers={404: not_found})
