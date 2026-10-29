"""使用标准日志、Prometheus 和 OpenTelemetry 记录低基数 RPC 遥测。"""
import logging
from datetime import UTC, datetime

from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from prometheus_client import CollectorRegistry, Counter, Summary, generate_latest
from pythonjsonlogger.json import JsonFormatter

from lisops_ai.observability.tracing import RpcTrace


def configure_logging() -> None:
    """配置唯一 JSON 日志出口；第三方日志也使用相同格式化器。"""
    handler = logging.StreamHandler()
    handler.setFormatter(JsonFormatter())
    logging.basicConfig(level=logging.INFO, handlers=[handler], force=True)


class RpcTelemetry:
    """持有进程遥测资源，按服务、RPC 和结果记录指标而不记录业务标识标签。"""

    def __init__(self, environment: str):
        """创建隔离指标注册表与实际 SDK 追踪器，避免多实例重复注册。"""
        self.environment = environment
        self.registry = CollectorRegistry()
        labels = ("service", "rpc", "outcome")
        self.requests = Counter("lisops_ai_rpc_requests", "Completed RPC requests", labels,
                                registry=self.registry)
        self.duration = Summary("lisops_ai_rpc_duration_seconds", "RPC duration in seconds", labels,
                                registry=self.registry)
        self.provider = TracerProvider(resource=Resource.create({
            "service.name": "ai-service", "service.version": "0.1.0",
            "deployment.environment.name": environment,
        }))
        self.tracer = self.provider.get_tracer("lisops.ai.rpc")

    def _log(self, event: str, fields: dict) -> None:
        """输出固定公共字段，JSON 编码交由成熟格式化器完成。"""
        logging.getLogger("lisops.ai").info({
            "timestamp": datetime.now(UTC).isoformat(), "level": "INFO",
            "service": "ai-service", "serviceVersion": "0.1.0",
            "environment": self.environment, "event": event,
            "traceId": None, "spanId": None, "requestId": None, **fields,
        })

    def log_startup(self) -> None:
        """记录真实部署环境及当前合成能力。"""
        self._log("service.started", {"outcome": "ready", "durationMs": 0,
                                      "capability": "SYNTHETIC_ONLY"})

    def record(self, rpc: str, outcome: str, elapsed: float, trace: RpcTrace | None) -> None:
        """记录完成、拒绝与取消；未验证的请求头不进入日志或指标标签。"""
        labels = {"service": "ai-service", "rpc": rpc, "outcome": outcome}
        self.requests.labels(**labels).inc()
        self.duration.labels(**labels).observe(elapsed)
        trace_fields = {} if trace is None else {
            "traceId": trace.trace_id, "spanId": trace.span_id, "requestId": trace.request_id,
        }
        self._log("diagnosis.rpc.completed", {"outcome": outcome, "rpc": rpc,
                                              "durationMs": round(elapsed * 1000, 3), **trace_fields})

    def prometheus(self) -> str:
        """由官方 exposition 编码器导出当前注册表。"""
        return generate_latest(self.registry).decode("utf-8")

    def close(self) -> None:
        """结束追踪器资源，不影响其他进程内 SDK 实例。"""
        self.provider.shutdown()
