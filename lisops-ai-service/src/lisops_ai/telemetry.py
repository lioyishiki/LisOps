"""RPC 结构化日志和按低基数维度聚合的运行指标。"""
import json
import logging
import secrets
from collections import Counter
from dataclasses import dataclass
from datetime import UTC, datetime


@dataclass(frozen=True)
class RpcTrace:
    """保存 RPC 的追踪、请求和本地 span 标识，用于关联结构化日志。

    Attributes:
        trace_id: 沿用上游的调用链标识。
        request_id: 沿用上游的请求标识。
        span_id: 当前服务新建的子 span 标识。
    """

    trace_id: str
    request_id: str
    span_id: str

    @classmethod
    def child(cls, trace_id: str, request_id: str):
        """沿用调用链与请求标识，同时生成本服务自己的随机子 span 标识。

        Args:
            trace_id: 需要沿用的三十二位十六进制调用链标识。
            request_id: 需要沿用的有界请求标识。

        Returns:
            带随机十六位十六进制 span_id 的不可变 RpcTrace。
        """
        return cls(trace_id, request_id, secrets.token_hex(8))


class RpcTelemetry:
    """聚合 RPC 次数与耗时，并输出固定字段的结构化日志和低基数指标。

    Attributes:
        environment: 输出到结构化日志的部署环境。
        counts: 按 RPC 名称和结果累计的调用次数。
        duration_seconds: 按相同维度累计的耗时秒数。
    """

    def __init__(self, environment: str):
        """保存部署环境并初始化按 RPC 类型与结果聚合的计数器。

        Args:
            environment: 日志中记录的部署环境名称，独立于服务运行模式。
        """
        self.environment = environment
        self.counts: Counter[tuple[str, str]] = Counter()
        self.duration_seconds: Counter[tuple[str, str]] = Counter()

    def log_startup(self) -> None:
        """输出真实部署环境与当前合成能力，避免把测试运行模式当作部署环境。"""
        logging.getLogger("lisops.ai").info(json.dumps({
            "timestamp": datetime.now(UTC).isoformat(), "level": "INFO",
            "service": "ai-service", "serviceVersion": "0.1.0",
            "environment": self.environment, "event": "service.started",
            "traceId": None, "spanId": None, "requestId": None,
            "outcome": "ready", "durationMs": 0, "capability": "SYNTHETIC_ONLY",
        }, separators=(",", ":")))

    def record(self, rpc: str, outcome: str, elapsed: float, trace: RpcTrace) -> None:
        """累计调用次数和耗时，并以追踪标识关联完成日志。

        Args:
            rpc: 被记录的 RPC 方法名称，用于固定维度的日志和指标标签。
            outcome: 当前调用的结果类别，用于日志和指标分组。
            elapsed: 当前调用实际消耗的秒数。
            trace: 已校验的 RpcTrace，包含当前调用链、请求和子 span 标识。
        """
        self.counts[(rpc, outcome)] += 1
        self.duration_seconds[(rpc, outcome)] += elapsed
        logging.getLogger("lisops.ai").info(json.dumps({
            "timestamp": datetime.now(UTC).isoformat(), "level": "INFO",
            "service": "ai-service", "serviceVersion": "0.1.0",
            "environment": self.environment, "event": "diagnosis.rpc.completed",
            "traceId": trace.trace_id, "spanId": trace.span_id,
            "requestId": trace.request_id, "outcome": outcome,
            "durationMs": round(elapsed * 1000, 3), "rpc": rpc,
        }, separators=(",", ":")))

    def prometheus(self) -> str:
        """渲染按 RPC 和结果聚合的 Prometheus 指标，避免请求标识形成高基数标签。

        Returns:
            以换行结尾的 Prometheus 文本；标签仅包含服务、RPC 名称和结果。
        """
        lines = []
        for rpc, outcome in sorted(self.counts):
            labels = f'service="ai-service",rpc="{rpc}",outcome="{outcome}"'
            lines.append(f"lisops_ai_rpc_requests_total{{{labels}}} {self.counts[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_sum{{{labels}}} {self.duration_seconds[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_count{{{labels}}} {self.counts[rpc, outcome]}")
        return "\n".join(lines) + "\n"
