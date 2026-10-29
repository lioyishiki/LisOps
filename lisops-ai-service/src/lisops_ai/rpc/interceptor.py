"""使用 grpc.aio 官方拦截扩展统一 RPC 身份、追踪、期限和完成遥测。"""
import asyncio
import time
from contextlib import asynccontextmanager, contextmanager

import grpc
from opentelemetry.trace import SpanKind, Status, StatusCode

from lisops_ai.observability.telemetry import RpcTelemetry
from lisops_ai.observability.tracing import CURRENT_TRACE, RpcTrace
from lisops_ai.rpc.request_validation import validate_deadline, validated_trace

DEADLINES = {"Diagnose": 60, "Cancel": 5, "Health": 2}


class RpcBoundaryInterceptor(grpc.aio.ServerInterceptor):
    """为当前服务的流式与单响应方法应用同一可信调用边界。"""

    def __init__(self, telemetry: RpcTelemetry, allowed_client: str | None):
        """保存遥测与工作负载身份规则，不引入重试或第二套 RPC 传输。"""
        self.telemetry = telemetry
        self.allowed_client = allowed_client

    async def intercept_service(self, continuation, call_details):
        """保留生成协议的序列化器，仅替换业务执行前后的边界。"""
        handler = await continuation(call_details)
        method = call_details.method.rsplit("/", 1)[-1]
        if (handler is None or method not in DEADLINES or
                not call_details.method.startswith("/lisops.ai.v1.DiagnosisService/")):
            return handler
        if handler.response_streaming:
            return self._stream_handler(handler, method)
        return self._single_handler(handler, method)

    def _stream_handler(self, handler, method: str):
        """复用生成器的序列化器，保留流取消和自然结束边界。"""
        async def response_stream(request, context):
            """将完整流生命周期纳入身份、期限和遥测边界。"""
            async with self._observe(method, context):
                async for response in handler.unary_stream(request, context):
                    yield response
        return grpc.unary_stream_rpc_method_handler(
            response_stream, request_deserializer=handler.request_deserializer,
            response_serializer=handler.response_serializer)

    def _single_handler(self, handler, method: str):
        """保留单响应生成器的序列化和异常传播合同。"""
        async def single_response(request, context):
            """将单响应方法纳入相同边界并测量实际执行耗时。"""
            async with self._observe(method, context):
                return await handler.unary_unary(request, context)
        return grpc.unary_unary_rpc_method_handler(
            single_response, request_deserializer=handler.request_deserializer,
            response_serializer=handler.response_serializer)

    @asynccontextmanager
    async def _observe(self, method: str, context):
        """在所有出口记录一次调用；拒绝发生在创建业务运行之前。"""
        started, outcome, trace = time.perf_counter(), "rejected", None
        try:
            parent = await validated_trace(context, self.allowed_client)
            with self._span(method, parent, context) as trace:
                await validate_deadline(context, DEADLINES[method])
                outcome = "failure"
                yield
                outcome = "success"
        except asyncio.CancelledError:
            outcome = "cancelled"
            raise
        finally:
            self.telemetry.record(method, outcome, time.perf_counter() - started, trace)

    @contextmanager
    def _span(self, method, parent, context):
        """显式禁止 SDK 记录原始异常，以保持节点故障脱敏合同。"""
        with self.telemetry.tracer.start_as_current_span(
                method, context=parent.context, kind=SpanKind.SERVER,
                record_exception=False, set_status_on_exception=False) as span:
            token = CURRENT_TRACE.set(RpcTrace.from_span(span, parent.request_id))
            try:
                yield CURRENT_TRACE.get()
            finally:
                if context.cancelled() or context.code() not in {None, grpc.StatusCode.OK}:
                    span.set_status(Status(StatusCode.ERROR, "RPC_FAILED"))
                CURRENT_TRACE.reset(token)
