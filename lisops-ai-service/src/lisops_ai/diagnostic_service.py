# 合成诊断 RPC 实现：执行图、运行去重、取消和终态管理。
import asyncio
import time

import grpc
from langgraph.errors import GraphRecursionError

from lisops.ai.v1 import diagnosis_pb2 as protocol
from lisops.ai.v1 import diagnosis_pb2_grpc as rpc
from lisops_ai.request_validation import (
    OPAQUE_ID, validate_deadline, validate_diagnosis, validated_trace,
)
from lisops_ai.synthetic_graph import compile_synthetic_graph
from lisops_ai.telemetry import RpcTelemetry


# 实现合成诊断 gRPC 边界、运行去重与取消管理，当前不执行真实业务诊断。
class DiagnosticService(rpc.DiagnosisServiceServicer):
    # 编译合成图并初始化运行容量、终态记录与遥测依赖。
    def __init__(self, profile: str, telemetry: RpcTelemetry, allowed_client: str | None):
        self.profile = profile
        self.telemetry = telemetry
        self.allowed_client = allowed_client
        self.graph = compile_synthetic_graph()
        self.active: dict[tuple[str, str], asyncio.Task] = {}
        self.terminal: set[tuple[str, str]] = set()
        self.cancelled_count = 0

    # 校验身份、预算和运行标识后流式输出合成图事件，结束或取消时统一释放运行槽。
    async def Diagnose(self, request, context):
        trace = await validated_trace(context, self.allowed_client)
        await validate_deadline(context, 60)
        await validate_diagnosis(request, context, trace)
        delay = await self._test_delay(context)
        key = (request.diagnosis_id, request.run_id)
        await self._claim_run(key, context)
        started = time.monotonic()
        outcome = "failure"
        try:
            await context.send_initial_metadata((("x-request-id", trace.request_id),))
            await asyncio.sleep(delay)
            async for event in self._synthetic_events(request):
                yield event
            outcome = "success"
        except asyncio.CancelledError:
            self.cancelled_count += 1
            outcome = "cancelled"
            raise
        except GraphRecursionError:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "SUPERSTEP_BUDGET_EXCEEDED")
        except Exception:
            # RPC 边界必须隐藏节点异常，避免向客户端或 gRPC 日志泄露内部错误消息。
            await context.abort(grpc.StatusCode.INTERNAL, "INTERNAL_DIAGNOSIS_FAILURE")
        finally:
            # 成功、图异常与取消都必须走同一路径释放槽位，终态标识继续阻止重复执行。
            self._release_run(key)
            self.telemetry.record("Diagnose", outcome, time.monotonic() - started, trace)

    # 在事件循环中占用唯一运行标识，同时限制活动数与累计内存容量。
    async def _claim_run(self, key, context) -> None:
        if key in self.active or key in self.terminal:
            await context.abort(grpc.StatusCode.FAILED_PRECONDITION, "RUN_ALREADY_USED")
        if len(self.active) >= 32:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "ACTIVE_RUN_LIMIT")
        if len(self.active) + len(self.terminal) >= 1024:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "IN_MEMORY_RUN_CAPACITY")
        # 本方法在登记前没有普通等待点；同一事件循环内的检查与占用连续完成。
        self.active[key] = asyncio.current_task()

    # 移除活动任务并保留终态标记，防止同一运行标识被重复执行。
    def _release_run(self, key) -> None:
        del self.active[key]
        self.terminal.add(key)

    # 按活动上限与累计运行容量判断服务是否仍可接收新诊断。
    def can_accept_run(self) -> bool:
        return len(self.active) < 32 and len(self.active) + len(self.terminal) < 1024

    # 仅在测试模式接受固定延迟注入，用于验证超时与取消，不向其他模式开放。
    async def _test_delay(self, context) -> float:
        configured = [entry[1] for entry in context.invocation_metadata()
                      if entry[0] == "x-lisops-test-delay-ms"]
        if not configured:
            return 0
        if self.profile != "test" or configured != ["2000"]:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "TEST_INJECTION_DISABLED")
        return 2.0

    # 把 LangGraph 节点更新转换为有序进度、合成结论和唯一终止事件。
    async def _synthetic_events(self, request):
        sequence = 0
        summary = ""
        graph_input = {"case_type": request.case_type, "prepared": False, "summary": ""}
        # 将 RPC 预算交给图运行时执行，循环图也必须受同一上限约束。
        configuration = {"recursion_limit": request.superstep_budget}
        async for update in self.graph.astream(graph_input, configuration, stream_mode="updates"):
            sequence += 1
            node = next(iter(update))
            summary = update[node].get("summary", summary)
            yield self._event(request, sequence, progress=protocol.Progress(
                step_code=f"SYNTHETIC_{node.upper()}", supersteps_used=sequence))
        yield self._event(request, sequence + 1, conclusion=protocol.DiagnosisConclusion(
            summary=summary, assessment="INSUFFICIENT_EVIDENCE"))
        yield self._event(request, sequence + 2, terminal=protocol.Terminal(
            outcome=protocol.Terminal.SUCCEEDED, reason_code="SYNTHETIC_ONLY",
            supersteps_used=sequence))

    # 为诊断事件统一附加运行身份、递增序列、发送时间和追踪标识。
    @staticmethod
    def _event(request, sequence: int, **body):
        return protocol.DiagnosisEvent(
            diagnosis_id=request.diagnosis_id, run_id=request.run_id,
            sequence=sequence, emitted_at_unix_ms=time.time_ns() // 1_000_000,
            trace_id=request.trace_id, **body)

    # 校验取消请求后取消活动任务，对已终止或未知运行返回稳定状态。
    async def Cancel(self, request, context):
        trace = await validated_trace(context, self.allowed_client)
        await validate_deadline(context, 5)
        identifiers = (request.diagnosis_id, request.run_id, request.request_id)
        if not all(OPAQUE_ID.fullmatch(identifier) for identifier in identifiers):
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "INVALID_IDENTIFIER")
        if request.request_id != trace.request_id:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "REQUEST_ID_MISMATCH")
        key = (request.diagnosis_id, request.run_id)
        state = protocol.CancelResponse.UNKNOWN_RUN
        if key in self.active:
            self.active[key].cancel()
            state = protocol.CancelResponse.REQUESTED
        elif key in self.terminal:
            state = protocol.CancelResponse.ALREADY_TERMINAL
        self.telemetry.record("Cancel", "success", 0, trace)
        return protocol.CancelResponse(diagnosis_id=key[0], run_id=key[1], state=state)

    # 校验健康查询的身份和服务名，按运行容量报告是否可接受诊断。
    async def Health(self, request, context):
        trace = await validated_trace(context, self.allowed_client)
        await validate_deadline(context, 2)
        if request.service not in {"", "lisops.ai.v1.DiagnosisService"}:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "UNKNOWN_SERVICE")
        self.telemetry.record("Health", "success", 0, trace)
        status = protocol.HealthResponse.SERVING if self.can_accept_run() else protocol.HealthResponse.NOT_SERVING
        return protocol.HealthResponse(status=status,
                                       contract_version="lisops.ai.v1")
