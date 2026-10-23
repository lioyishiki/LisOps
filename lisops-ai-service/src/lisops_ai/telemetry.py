import json
import logging
import secrets
from collections import Counter
from dataclasses import dataclass
from datetime import UTC, datetime


@dataclass(frozen=True)
class RpcTrace:
    trace_id: str
    request_id: str
    span_id: str

    @classmethod
    def child(cls, trace_id: str, request_id: str):
        return cls(trace_id, request_id, secrets.token_hex(8))


class RpcTelemetry:
    def __init__(self, environment: str):
        self.environment = environment
        self.counts: Counter[tuple[str, str]] = Counter()
        self.duration_seconds: Counter[tuple[str, str]] = Counter()

    def log_startup(self) -> None:
        logging.getLogger("lisops.ai").info(json.dumps({
            "timestamp": datetime.now(UTC).isoformat(), "level": "INFO",
            "service": "ai-service", "serviceVersion": "0.1.0",
            "environment": self.environment, "event": "service.started",
            "traceId": None, "spanId": None, "requestId": None,
            "outcome": "ready", "durationMs": 0, "capability": "SYNTHETIC_ONLY",
        }, separators=(",", ":")))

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

    def prometheus(self) -> str:
        lines = []
        for rpc, outcome in sorted(self.counts):
            labels = f'service="ai-service",rpc="{rpc}",outcome="{outcome}"'
            lines.append(f"lisops_ai_rpc_requests_total{{{labels}}} {self.counts[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_sum{{{labels}}} {self.duration_seconds[rpc, outcome]}")
            lines.append(f"lisops_ai_rpc_duration_seconds_count{{{labels}}} {self.counts[rpc, outcome]}")
        return "\n".join(lines) + "\n"
