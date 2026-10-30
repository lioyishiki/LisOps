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
    """持有进程遥测资源，按服务、RPC 和结果记录指标而不记录业务标识标签。

    Attributes:
        environment: 固定写入日志和追踪资源的部署环境标识。
        registry: 当前服务实例独享的 Prometheus 注册表。
        requests: 按固定低基数维度累计 RPC 完成次数的计数器。
        duration: 按相同维度记录实际耗时总和与次数的摘要。
        provider: 当前服务实例拥有并负责关闭的 OpenTelemetry SDK 提供者。
        tracer: 为 RPC 创建真实服务端 span 的追踪器。
    """

    def __init__(self, environment: str):
        """创建隔离指标注册表与实际 SDK 追踪器，避免多实例重复注册。

        Args:
            environment: 已由启动配置校验的部署环境名称。
        """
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
        """输出固定公共字段，JSON 编码交由成熟格式化器完成。

        Args:
            event: 当前固定日志事件名称。
            fields: 当前事件的已脱敏字段，可覆盖公共字段中的追踪占位值。
        """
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
        """记录完成、拒绝与取消；未验证的请求头不进入日志或指标标签。

        Args:
            rpc: 当前服务已知的 RPC 方法名称。
            outcome: 成功、失败、拒绝或取消等固定结果类别。
            elapsed: 从当前 RPC 边界开始测得的实际耗时，单位为秒。
            trace: 已验证并建立 span 的追踪身份；认证或头校验失败时为 None。
        """
        labels = {"service": "ai-service", "rpc": rpc, "outcome": outcome}
        self.requests.labels(**labels).inc()
        self.duration.labels(**labels).observe(elapsed)
        trace_fields = {} if trace is None else {
            "traceId": trace.trace_id, "spanId": trace.span_id, "requestId": trace.request_id,
        }
        self._log("diagnosis.rpc.completed", {"outcome": outcome, "rpc": rpc,
                                              "durationMs": round(elapsed * 1000, 3), **trace_fields})

    def prometheus(self) -> str:
        """由官方 exposition 编码器导出当前注册表。

        Returns:
            当前服务注册表的 UTF-8 Prometheus 文本 exposition。
        """
        return generate_latest(self.registry).decode("utf-8")

    def close(self) -> None:
        """结束追踪器资源，不影响其他进程内 SDK 实例。"""
        self.provider.shutdown()
