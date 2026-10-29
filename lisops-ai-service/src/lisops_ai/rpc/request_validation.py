"""不可信 RPC 输入的工作负载身份、追踪、期限与预算校验。"""
import re

import grpc

from lisops_ai.observability.tracing import RpcParent, RpcTrace, extracted_parent

OPAQUE_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}\Z")
TRACEPARENT = re.compile(r"00-([0-9a-f]{32})-([0-9a-f]{16})-([0-9a-f]{2})\Z")


async def validated_trace(context, allowed_client: str | None) -> RpcParent:
    """校验生产工作负载证书身份及唯一追踪元数据，再提取标准上游上下文。

    Args:
        context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。
        allowed_client: 生产模式允许的客户端证书公共名称；为 None 时不检查工作负载名称。

    Returns:
        通过严格校验后由 OpenTelemetry 提取的上游上下文与请求标识。

    Raises:
        grpc.aio.AbortError: 工作负载证书名称不允许，追踪头不唯一、缺失或格式无效。
    """
    if allowed_client is not None:
        names = context.auth_context().get("x509_common_name", [])
        if allowed_client.encode() not in names:
            await context.abort(grpc.StatusCode.PERMISSION_DENIED, "WORKLOAD_IDENTITY_REQUIRED")
    metadata = list(context.invocation_metadata())
    traceparents = [entry[1] for entry in metadata if entry[0] == "traceparent"]
    request_ids = [entry[1] for entry in metadata if entry[0] == "x-request-id"]
    # 元数据必须恰好出现一次，避免不同代理或服务对重复追踪头采用不同值。
    if len(traceparents) != 1 or len(request_ids) != 1:
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "TRACE_CONTEXT_REQUIRED")
    trace_match = TRACEPARENT.fullmatch(traceparents[0])
    if (not trace_match or trace_match[1] == "0" * 32 or
            trace_match[2] == "0" * 16 or not OPAQUE_ID.fullmatch(request_ids[0])):
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_TRACE_CONTEXT")
    return extracted_parent(traceparents[0], request_ids[0])


async def validate_deadline(context, maximum_seconds: float) -> None:
    """要求调用方提供不超过上限的截止时间，避免诊断请求无限占用服务。

    Args:
        context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。
        maximum_seconds: 调用方截止时间允许的最大剩余秒数。

    Raises:
        grpc.aio.AbortError: 调用未设置截止时间，或剩余时间超过允许上限。
    """
    remaining = context.time_remaining()
    if remaining is None or remaining > maximum_seconds:
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "BOUNDED_DEADLINE_REQUIRED")


async def validate_diagnosis(request, context, trace: RpcTrace) -> None:
    """在 RPC 边界校验业务标识、时间窗口、诊断类型、执行预算与消息大小。

    Args:
        request: 待校验的 DiagnoseRequest，尚不可用于开始图执行。
        context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。
        trace: 已校验的 RpcTrace，包含当前调用链、请求和子 span 标识。

    Raises:
        grpc.aio.AbortError: 标识、追踪、类型或窗口无效，或工具、图步数及序列化大小超出预算。
    """
    fields = (request.diagnosis_id, request.run_id, request.host_id,
              request.evidence_snapshot_id, request.policy_version)
    if not all(OPAQUE_ID.fullmatch(identifier) for identifier in fields):
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_IDENTIFIER")
    if request.trace_id != trace.trace_id or request.case_type not in {"CPU", "MEMORY", "DISK"}:
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_DIAGNOSIS_FIELDS")
    if not 0 < request.window_start_unix_ms < request.window_end_unix_ms:
        await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_TIME_WINDOW")
    if not 1 <= request.tool_call_budget <= 8 or not 1 <= request.superstep_budget <= 32:
        await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "DIAGNOSIS_BUDGET_EXCEEDED")
    if request.ByteSize() > 65536:
        await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "REQUEST_TOO_LARGE")
