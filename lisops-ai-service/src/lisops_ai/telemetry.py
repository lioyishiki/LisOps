# RPC 结构化日志和按低基数维度聚合的运行指标。
import json
import logging
import secrets
from collections import Counter
from dataclasses import dataclass
from datetime import UTC, datetime


# 保存 RPC 的追踪、请求和本地 span 标识，用于关联结构化日志。
@dataclass(frozen=True)
class RpcTrace:
    trace_id: str
    request_id: str
    span_id: str

    # 沿用调用链与请求标识，同时生成本服务自己的随机子 span 标识。
    @classmethod
    def child(cls, trace_id: str, request_id: str):
        return cls(trace_id, request_id, secrets.token_hex(8))


# 聚合 RPC 次数与耗时，并输出固定字段的结构化日志和低基数指标。
class RpcTelemetry:
    # 保存部署环境并初始化按 RPC 类型与结果聚合的计数器。
    def __init__(self, environment: str):
        self.environment = environment
        self.counts: Counter[tuple[str, str]] = Counter()
        self.duration_seconds: Counter[tuple[str, str]] = Counter()

    # 输出真实部署环境与当前合成能力，避免把测试运行模式当作部署环境。
    def log_startup(self) -> None:
        logging.getLogger("lisops.ai").info(json.dumps({
            "timestamp": datetime.now(UTC).isoformat(), "level": "INFO",
            "service": "ai-service", "serviceVersion": "0.1.0",
            "environment": self.environment, "event": "service.started",
            "traceId": None, "spanId": None, "requestId": None,
            "outcome": "ready", "durationMs": 0, "capability": "SYNTHETIC_ONLY",
        }, separators=(",", ":")))

    # 累计调用次数和耗时，并以追踪标识关联完成日志。
    def record(self, rpc: str, outcome: str, elapsed: float, trace: RpcTrace) -> None:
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

    # 渲染按 RPC 和结果聚合的 Prometheus 指标，避免请求标识形成高基数标签。
    def prometheus(self) -> str:
        lines = []
        for rpc, outcome in sorted(self.counts):
            labels = f'service="ai-service",rpc="{rpc}",outcome="{outcome}"'
            lines.append(f"lisops_ai_rpc_requests_total{{{labels}}} {self.counts[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_sum{{{labels}}} {self.duration_seconds[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_count{{{labels}}} {self.counts[rpc, outcome]}")
        return "\n".join(lines) + "\n"
