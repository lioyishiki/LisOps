"""通过 OpenTelemetry 标准上下文关联 RPC 日志与服务端 span。"""
from contextvars import ContextVar
from dataclasses import dataclass

from opentelemetry.context import Context
from opentelemetry.trace import Span
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator


@dataclass(frozen=True)
class RpcParent:
    """保存通过边界校验的上游上下文与请求身份。"""

    context: Context
    request_id: str


@dataclass(frozen=True)
class RpcTrace:
    """保存当前真实服务端 span 的调用链、请求与 span 标识。"""

    trace_id: str
    request_id: str
    span_id: str

    @classmethod
    def from_span(cls, span: Span, request_id: str) -> "RpcTrace":
        """从 SDK 创建的 span 读取标识，避免自行生成平行追踪身份。"""
        span_context = span.get_span_context()
        return cls(f"{span_context.trace_id:032x}", request_id, f"{span_context.span_id:016x}")


CURRENT_TRACE: ContextVar[RpcTrace] = ContextVar("lisops_rpc_trace")


def extracted_parent(traceparent: str, request_id: str) -> RpcParent:
    """提取已通过严格头校验的 W3C 上游上下文。"""
    return RpcParent(TraceContextTextMapPropagator().extract({"traceparent": traceparent}), request_id)


def current_trace() -> RpcTrace:
    """读取拦截器建立的当前 RPC 身份；业务入口只能在此边界内执行。"""
    return CURRENT_TRACE.get()
