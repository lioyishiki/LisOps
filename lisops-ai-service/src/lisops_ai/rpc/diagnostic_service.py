"""合成诊断 RPC 实现：执行图、运行去重、取消和终态管理。"""
import asyncio
import time

import grpc
from langgraph.errors import GraphRecursionError

from lisops.ai.v1 import diagnosis_pb2 as protocol
from lisops.ai.v1 import diagnosis_pb2_grpc as rpc
from lisops_ai.rpc.request_validation import (
    OPAQUE_ID, validate_deadline, validate_diagnosis, validated_trace,
)
from lisops_ai.runtime.telemetry import RpcTelemetry
from lisops_ai.workflows.synthetic_graph import compile_synthetic_graph


class DiagnosticService(rpc.DiagnosisServiceServicer):
    """实现合成诊断 gRPC 边界、运行去重与取消管理，当前不执行真实业务诊断。

    Attributes:
        profile: 控制身份与测试注入规则的运行模式。
        telemetry: 记录 RPC 结果的遥测实例。
        allowed_client: 允许访问的客户端证书公共名称；None 表示不检查名称。
        graph: 已经编译的两节点合成诊断图。
        active: 以诊断与运行标识二元组索引的活动任务。
        terminal: 已结束运行的标识集合，用于拒绝运行标识复用。
        cancelled_count: 已捕获任务取消的次数，供测试观测。
    """

    def __init__(self, profile: str, telemetry: RpcTelemetry, allowed_client: str | None):
        """编译合成图并初始化运行容量、终态记录与遥测依赖。

        Args:
            profile: 服务运行模式，用于控制生产身份校验和仅测试可用的注入行为。
            telemetry: 记录当前 RPC 日志、次数与耗时的 RpcTelemetry 实例。
            allowed_client: 生产模式允许的客户端证书公共名称；为 None 时不检查工作负载名称。
        """
        self.profile = profile
        self.telemetry = telemetry
        self.allowed_client = allowed_client
        self.graph = compile_synthetic_graph()
        self.active: dict[tuple[str, str], asyncio.Task] = {}
        self.terminal: set[tuple[str, str]] = set()
        self.cancelled_count = 0

    async def Diagnose(self, request, context):
        """校验身份、预算和运行标识后流式输出合成图事件，结束或取消时统一释放运行槽。

        Args:
            request: DiagnoseRequest，包含诊断身份、时间窗口、追踪信息和执行预算。
            context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。

        Yields:
            按序发送的 DiagnosisEvent，包括节点进度、合成结论和最终终止事件。

        Raises:
            grpc.aio.AbortError: 身份、元数据、期限、输入或容量不满足要求，或图执行发生失败；RPC 以对应状态终止。
            asyncio.CancelledError: 调用方取消或截止时间使当前任务被取消；运行槽仍在 finally 中释放。
        """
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

    async def _claim_run(self, key, context) -> None:
        """在事件循环中占用唯一运行标识，同时限制活动数与累计内存容量。

        Args:
            key: 由 diagnosis_id 与 run_id 组成的运行唯一键。
            context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。

        Raises:
            grpc.aio.AbortError: 运行标识已使用、活动运行达到三十二个或累计运行达到一千零二十四个。
        """
        if key in self.active or key in self.terminal:
            await context.abort(grpc.StatusCode.FAILED_PRECONDITION, "RUN_ALREADY_USED")
        if len(self.active) >= 32:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "ACTIVE_RUN_LIMIT")
        if len(self.active) + len(self.terminal) >= 1024:
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "IN_MEMORY_RUN_CAPACITY")
        # 本方法在登记前没有普通等待点；同一事件循环内的检查与占用连续完成。
        self.active[key] = asyncio.current_task()

    def _release_run(self, key) -> None:
        """移除活动任务并保留终态标记，防止同一运行标识被重复执行。

        Args:
            key: 已由当前任务成功占用的运行唯一键。
        """
        del self.active[key]
        self.terminal.add(key)

    def can_accept_run(self) -> bool:
        """按活动上限与累计运行容量判断服务是否仍可接收新诊断。

        Returns:
            活动数小于三十二且活动与终态总数小于一千零二十四时为 True。
        """
        return len(self.active) < 32 and len(self.active) + len(self.terminal) < 1024

    async def _test_delay(self, context) -> float:
        """仅在测试模式接受固定延迟注入，用于验证超时与取消，不向其他模式开放。

        Args:
            context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。

        Returns:
            未注入时为零秒；测试模式下唯一允许的固定注入为两秒。

        Raises:
            grpc.aio.AbortError: 非测试模式携带延迟注入，或注入值不是唯一的 2000 毫秒。
        """
        configured = [entry[1] for entry in context.invocation_metadata()
                      if entry[0] == "x-lisops-test-delay-ms"]
        if not configured:
            return 0
        if self.profile != "test" or configured != ["2000"]:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "TEST_INJECTION_DISABLED")
        return 2.0

    async def _synthetic_events(self, request):
        """把 LangGraph 节点更新转换为有序进度、合成结论和唯一终止事件。

        Args:
            request: 已校验的 DiagnoseRequest，提供运行身份、用例类型和图步数预算。

        Yields:
            递增序列的进度、合成结论及成功终止事件；结论始终标记证据不足。

        Raises:
            GraphRecursionError: 合成图执行超过请求指定的 superstep_budget。
        """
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

    @staticmethod
    def _event(request, sequence: int, **body):
        """为诊断事件统一附加运行身份、递增序列、发送时间和追踪标识。

        Args:
            request: 提供诊断、运行和追踪标识的原 DiagnoseRequest。
            sequence: 本条事件在当前运行中的递增序号。
            **body: 事件的 progress、conclusion 或 terminal 等 protobuf 字段。

        Returns:
            附带当前毫秒时间与运行身份的 DiagnosisEvent。
        """
        return protocol.DiagnosisEvent(
            diagnosis_id=request.diagnosis_id, run_id=request.run_id,
            sequence=sequence, emitted_at_unix_ms=time.time_ns() // 1_000_000,
            trace_id=request.trace_id, **body)

    async def Cancel(self, request, context):
        """校验取消请求后取消活动任务，对已终止或未知运行返回稳定状态。

        Args:
            request: CancelRequest，指定诊断、运行及请求标识。
            context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。

        Returns:
            包含 REQUESTED、ALREADY_TERMINAL 或 UNKNOWN_RUN 状态的 CancelResponse；REQUESTED 不代表任务已停止。

        Raises:
            grpc.aio.AbortError: 调用身份、追踪、截止时间或取消标识无效，或请求标识不匹配。
        """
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

    async def Health(self, request, context):
        """校验健康查询的身份和服务名，按运行容量报告是否可接受诊断。

        Args:
            request: HealthRequest，其 service 为空或为完整诊断服务名。
            context: 当前 RPC 的 ServicerContext，提供认证、元数据、期限与终止操作。

        Returns:
            按当前容量报告 SERVING 或 NOT_SERVING，并携带合同版本的 HealthResponse。

        Raises:
            grpc.aio.AbortError: 调用上下文无效，或查询了不支持的服务名称。
        """
        trace = await validated_trace(context, self.allowed_client)
        await validate_deadline(context, 2)
        if request.service not in {"", "lisops.ai.v1.DiagnosisService"}:
            await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "UNKNOWN_SERVICE")
        self.telemetry.record("Health", "success", 0, trace)
        status = protocol.HealthResponse.SERVING if self.can_accept_run() else protocol.HealthResponse.NOT_SERVING
        return protocol.HealthResponse(status=status,
                                       contract_version="lisops.ai.v1")
