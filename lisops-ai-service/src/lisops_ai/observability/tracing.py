"""通过 OpenTelemetry 标准上下文关联 RPC 日志与服务端 span。"""
from contextvars import ContextVar
from dataclasses import dataclass

from opentelemetry.context import Context
from opentelemetry.trace import Span
from opentelemetry.trace.propagation.tracecontext import TraceContextTextMapPropagator


@dataclass(frozen=True)
class RpcParent:
    """保存通过边界校验的上游上下文与请求身份。

    Attributes:
        context: 标准 W3C 传播器提取的 OpenTelemetry 上游上下文。
        request_id: 已完成格式与唯一性校验的请求标识。
    """

    context: Context
    request_id: str


@dataclass(frozen=True)
class RpcTrace:
    """保存当前真实服务端 span 的调用链、请求与 span 标识。

    Attributes:
        trace_id: 当前调用链的三十二位小写十六进制标识。
        request_id: 当前 RPC 已验证的请求标识。
        span_id: 当前服务端 span 的十六位小写十六进制标识。
    """

    trace_id: str
    request_id: str
    span_id: str

    @classmethod
    def from_span(cls, span: Span, request_id: str) -> "RpcTrace":
        """从 SDK 创建的 span 读取标识，避免自行生成平行追踪身份。

        Args:
            span: 已由 SDK 创建的当前服务端 span。
            request_id: 当前 RPC 已验证的请求标识。

        Returns:
            与实际 span 上下文保持一致的不可变追踪身份。
        """
        span_context = span.get_span_context()
        return cls(f"{span_context.trace_id:032x}", request_id, f"{span_context.span_id:016x}")


CURRENT_TRACE: ContextVar[RpcTrace] = ContextVar("lisops_rpc_trace")


def extracted_parent(traceparent: str, request_id: str) -> RpcParent:
    """提取已通过严格头校验的 W3C 上游上下文。

    Args:
        traceparent: 已完成唯一性、格式和非零标识校验的追踪头。
        request_id: 已完成唯一性与格式校验的请求标识。

    Returns:
        标准传播器提取的父上下文与已验证请求标识。
    """
    return RpcParent(TraceContextTextMapPropagator().extract({"traceparent": traceparent}), request_id)


def current_trace() -> RpcTrace:
    """读取拦截器建立的当前 RPC 身份；业务入口只能在此边界内执行。

    Returns:
        当前异步调用上下文绑定的可信 RPC 追踪身份。

    Raises:
        LookupError: 调用发生在尚未建立 RPC 身份的上下文之外。
    """
    return CURRENT_TRACE.get()
