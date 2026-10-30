"""AI 基础能力的配置、LangGraph 与异步 gRPC 回归测试入口。"""
import asyncio
import importlib.metadata
import unittest
from unittest.mock import patch

import grpc
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter
from langgraph.errors import GraphRecursionError
from langgraph.graph import START, StateGraph

from lisops.ai.v1 import diagnosis_pb2 as protocol
from lisops.ai.v1.diagnosis_pb2_grpc import DiagnosisServiceStub, add_DiagnosisServiceServicer_to_server
from lisops_ai.configuration import ServerConfiguration, configuration_from_environment
from lisops_ai.rpc.diagnostic_service import DiagnosticService
from lisops_ai.runtime.server import build_server
from lisops_ai.observability.telemetry import RpcTelemetry
from lisops_ai.observability.tracing import RpcTrace
from lisops_ai.rpc.interceptor import RpcBoundaryInterceptor
from lisops_ai.workflows.synthetic_graph import SyntheticState, compile_synthetic_graph, prepare_synthetic

TRACE_ID = "1234567890abcdef1234567890abcdef"
METADATA = (("traceparent", f"00-{TRACE_ID}-1234567890abcdef-01"), ("x-request-id", "synthetic-request"))


def synthetic_request(run_id="synthetic-run"):
    """构造合法合成诊断请求，允许各用例指定独立运行标识。

    Args:
        run_id: 当前测试请求使用的独立运行标识。

    Returns:
        其余字段固定且符合边界约束的合成 DiagnoseRequest。
    """
    return protocol.DiagnoseRequest(
        diagnosis_id="synthetic-diagnosis", run_id=run_id, host_id="synthetic-host",
        case_type="CPU", window_start_unix_ms=1, window_end_unix_ms=2,
        evidence_snapshot_id="synthetic-snapshot", policy_version="synthetic-v1",
        trace_id=TRACE_ID, tool_call_budget=1, superstep_budget=4)


class GraphTests(unittest.IsolatedAsyncioTestCase):
    """验证合成图的异步状态、流式更新与递归预算。"""

    async def test_two_node_graph_async_and_stream(self):
        """核对依赖版本，并验证两节点执行结果与流式顺序。"""
        self.assertEqual("1.2.16", importlib.metadata.version("langgraph"))
        graph = compile_synthetic_graph()
        initial = {"case_type": "CPU", "prepared": False, "summary": ""}
        conclusion = await graph.ainvoke(initial, {"recursion_limit": 4})
        self.assertTrue(conclusion["prepared"])
        self.assertEqual("SYNTHETIC_ONLY: CPU transport check", conclusion["summary"])
        streamed = [update async for update in graph.astream(initial, {"recursion_limit": 4})]
        self.assertEqual(["prepare", "conclude"], [next(iter(update)) for update in streamed])

    async def test_cycle_fails_at_recursion_limit(self):
        """构造循环图，验证递归预算耗尽时显式失败。"""
        graph = StateGraph(SyntheticState)
        graph.add_node("loop", prepare_synthetic)
        graph.add_edge(START, "loop")
        graph.add_edge("loop", "loop")
        with self.assertRaises(GraphRecursionError):
            await graph.compile().ainvoke({"case_type": "CPU", "prepared": False, "summary": ""},
                                         {"recursion_limit": 2})


class ConfigurationTests(unittest.TestCase):
    """验证启动配置的传输、安全边界与部署环境语义。"""

    def test_default_production_requires_mutual_tls(self):
        """验证生产模式缺少双向 TLS 材料时拒绝启动。"""
        with self.assertRaisesRegex(ValueError, "TLS"):
            ServerConfiguration("production", "127.0.0.1", 50051).validate()

    def test_plaintext_public_binding_rejected(self):
        """验证本地和测试模式均禁止明文绑定公网地址。"""
        for profile in ("local", "test"):
            with self.assertRaisesRegex(ValueError, "loopback"):
                ServerConfiguration(profile, "0.0.0.0", 50051).validate()

    def test_port_boundaries(self):
        """验证非法端口被拒绝，最大有效端口可通过。"""
        for port in (0, -1, 65536):
            with self.assertRaisesRegex(ValueError, "PORT"):
                ServerConfiguration("local", "127.0.0.1", port).validate()
        ServerConfiguration("local", "127.0.0.1", 65535).validate()

    def test_environment_boundaries(self):
        # 覆盖一至三十二字符、空值或超长值、非法字符与非法首字符。
        """验证部署环境的长度、字符与首字符边界。"""
        for environment in ("a", "a" + "1" * 31, "g02-runtime"):
            ServerConfiguration("test", "127.0.0.1", 50051, environment=environment).validate()
        for environment in ("", "a" * 33, "Production", "g02_runtime", "1test", "qa\n"):
            with self.assertRaises(ValueError) as failure:
                ServerConfiguration("test", "127.0.0.1", 50051, environment=environment).validate()
            self.assertEqual("LISOPS_ENVIRONMENT: must match [a-z][a-z0-9-]{0,31}", str(failure.exception))

    def test_environment_is_independent_from_profile_and_preserves_constructor(self):
        """验证部署环境独立于运行模式，并保留既有构造默认值。"""
        self.assertEqual("local", ServerConfiguration("local", "127.0.0.1", 50051).environment)
        with patch.dict("os.environ", {"LISOPS_AI_PROFILE": "test", "LISOPS_ENVIRONMENT": "g02-runtime"}, clear=True):
            configuration = configuration_from_environment()
        self.assertEqual("test", configuration.profile)
        self.assertEqual("g02-runtime", configuration.environment)

    def test_server_logs_keep_deployment_environment_with_test_profile(self):
        """验证测试运行模式下启动与完成日志仍记录真实部署环境。"""
        configuration = ServerConfiguration("test", "127.0.0.1", 50051, environment="g02-runtime")
        with patch("lisops_ai.runtime.server.grpc.aio.server") as create_server:
            create_server.return_value.add_insecure_port.return_value = configuration.port
            _, service, telemetry = build_server(configuration)
        self.assertEqual("test", service.profile)
        with self.assertLogs("lisops.ai", level="INFO") as captured:
            telemetry.log_startup()
            telemetry.record("Diagnose", "success", 0.01, RpcTrace(TRACE_ID, "synthetic-request", "1234567890abcdef"))
        log_entries = [record.msg for record in captured.records]
        self.assertEqual(["service.started", "diagnosis.rpc.completed"], [entry["event"] for entry in log_entries])
        self.assertTrue(all(entry["environment"] == "g02-runtime" for entry in log_entries))
        telemetry.close()


class RpcTests(unittest.IsolatedAsyncioTestCase):
    """通过真实异步 gRPC 通道验证诊断流、输入拒绝、取消与资源释放。"""

    async def asyncSetUp(self):
        """为每个用例创建独立的本地 gRPC 服务与客户端通道。"""
        self.telemetry = RpcTelemetry("test")
        self.service = DiagnosticService("test")
        self.server = grpc.aio.server(interceptors=[RpcBoundaryInterceptor(self.telemetry, None)], options=(("grpc.max_receive_message_length", 65536),))
        add_DiagnosisServiceServicer_to_server(self.service, self.server)
        port = self.server.add_insecure_port("127.0.0.1:0")
        await self.server.start()
        self.channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.stub = DiagnosisServiceStub(self.channel)

    async def asyncTearDown(self):
        """关闭本用例创建的通道和服务，避免后台任务或监听泄漏。"""
        await self.channel.close()
        await self.server.stop(0)
        self.telemetry.close()

    async def collect(self, request, metadata=METADATA, timeout=0.5):
        """在有界截止时间内收集诊断事件，供 RPC 结果断言使用。

        Args:
            request: 通过当前本地 gRPC 通道发送的 DiagnoseRequest。
            metadata: 本次 RPC 附带的追踪元数据及可选测试注入头。
            timeout: 等待当前操作完成的最长秒数。

        Returns:
            按接收顺序收集的 DiagnosisEvent 列表。

        Raises:
            grpc.aio.AioRpcError: 服务拒绝输入、执行失败或 RPC 超时。
        """
        return [event async for event in self.stub.Diagnose(request, metadata=metadata, timeout=timeout)]

    async def wait_active(self, expected):
        """在一秒内等待目标活动数，并断言取消或超时已释放运行槽。

        Args:
            expected: 在一秒内期望收敛到的活动运行数量。

        Raises:
            AssertionError: 等待一秒后活动运行数仍不等于目标数量。
        """
        deadline = asyncio.get_running_loop().time() + 1
        while len(self.service.active) != expected and asyncio.get_running_loop().time() < deadline:
            await asyncio.sleep(0.005)
        self.assertEqual(expected, len(self.service.active))

    async def test_synthetic_stream_identity_metadata_and_metrics(self):
        """验证请求回显、事件序列、合成结论、终态与指标脱敏。"""
        call = self.stub.Diagnose(synthetic_request(), metadata=METADATA, timeout=0.5)
        headers = dict(await call.initial_metadata())
        events = [event async for event in call]
        self.assertEqual("synthetic-request", headers["x-request-id"])
        self.assertEqual([1, 2, 3, 4], [event.sequence for event in events])
        self.assertTrue(all(event.trace_id == TRACE_ID for event in events))
        self.assertEqual(protocol.Terminal.SUCCEEDED, events[-1].terminal.outcome)
        self.assertEqual("SYNTHETIC_ONLY", events[-1].terminal.reason_code)
        self.assertIn("SYNTHETIC_ONLY", events[-2].conclusion.summary)
        self.assertEqual("INSUFFICIENT_EVIDENCE", events[-2].conclusion.assessment)
        self.assertEqual(0, len(self.service.active))
        self.assertNotIn(TRACE_ID, self.telemetry.prometheus())

    async def test_invalid_argument_mapping(self):
        """验证未知诊断类型映射为参数错误。"""
        request = synthetic_request()
        request.case_type = "ARBITRARY_COMMAND"
        with self.assertRaises(grpc.aio.AioRpcError) as failure:
            await self.collect(request)
        self.assertEqual(grpc.StatusCode.INVALID_ARGUMENT, failure.exception.code())

    async def test_trace_and_missing_metadata_rejected(self):
        """验证追踪元数据缺失或格式错误均被拒绝。"""
        for metadata in ((), (("traceparent", "not-valid"), ("x-request-id", "r"))):
            with self.assertRaises(grpc.aio.AioRpcError) as failure:
                await self.collect(synthetic_request(), metadata)
            self.assertEqual(grpc.StatusCode.INVALID_ARGUMENT, failure.exception.code())

    async def test_w3c_reserved_trace_flags_preserved(self):
        """验证合法 traceparent 标志位不会被不必要地限制。"""
        metadata = (("traceparent", f"00-{TRACE_ID}-1234567890abcdef-03"), ("x-request-id", "synthetic-request"))
        self.assertEqual(4, len(await self.collect(synthetic_request(), metadata)))

    async def test_budget_boundaries(self):
        """验证零预算和超上限预算映射为资源耗尽。"""
        for budget in (0, 9):
            request = synthetic_request(str(budget))
            request.tool_call_budget = budget
            with self.assertRaises(grpc.aio.AioRpcError) as failure:
                await self.collect(request)
            self.assertEqual(grpc.StatusCode.RESOURCE_EXHAUSTED, failure.exception.code())

    async def test_same_run_reuse_rejected(self):
        """验证运行进入终态后不能复用同一标识执行。"""
        await self.collect(synthetic_request())
        with self.assertRaises(grpc.aio.AioRpcError) as failure:
            await self.collect(synthetic_request())
        self.assertEqual(grpc.StatusCode.FAILED_PRECONDITION, failure.exception.code())

    async def test_deadline_releases_within_one_second(self):
        """验证客户端超时可在一秒内停止执行并释放活动运行。"""
        started = asyncio.get_running_loop().time()
        with self.assertRaises(grpc.aio.AioRpcError) as failure:
            await self.collect(synthetic_request(), METADATA + (("x-lisops-test-delay-ms", "2000"),))
        self.assertEqual(grpc.StatusCode.DEADLINE_EXCEEDED, failure.exception.code())
        await self.wait_active(0)
        self.assertLess(asyncio.get_running_loop().time() - started, 1)

    async def test_cancellation_then_ten_successes(self):
        """验证主动取消释放资源，随后十次独立诊断仍正常执行。"""
        call = self.stub.Diagnose(synthetic_request(), metadata=METADATA +
                                  (("x-lisops-test-delay-ms", "2000"),), timeout=5)
        await call.initial_metadata()
        await self.wait_active(1)
        call.cancel()
        await self.wait_active(0)
        self.assertEqual(1, self.service.cancelled_count)
        for sequence in range(10):
            self.assertEqual(4, len(await self.collect(synthetic_request(f"after-cancel-{sequence}"))))
        self.assertEqual(0, len(self.service.active))

    async def test_cancel_rpc_idempotent_and_health(self):
        """验证终态取消响应稳定，并且健康检查仍报告可服务。"""
        await self.collect(synthetic_request())
        request = protocol.CancelRequest(diagnosis_id="synthetic-diagnosis", run_id="synthetic-run", request_id="synthetic-request")
        for _ in range(2):
            response = await self.stub.Cancel(request, metadata=METADATA, timeout=1)
            self.assertEqual(protocol.CancelResponse.ALREADY_TERMINAL, response.state)
        health = await self.stub.Health(protocol.HealthRequest(), metadata=METADATA, timeout=1)
        self.assertEqual(protocol.HealthResponse.SERVING, health.status)

    async def test_active_cancel_rpc_stops_execution(self):
        """验证 Cancel RPC 停止活动执行，重复取消返回已终止状态。"""
        call = self.stub.Diagnose(synthetic_request(), metadata=METADATA +
                                  (("x-lisops-test-delay-ms", "2000"),), timeout=5)
        await call.initial_metadata()
        request = protocol.CancelRequest(diagnosis_id="synthetic-diagnosis", run_id="synthetic-run", request_id="synthetic-request")
        cancelled = await self.stub.Cancel(request, metadata=METADATA, timeout=1)
        self.assertEqual(protocol.CancelResponse.REQUESTED, cancelled.state)
        await self.wait_active(0)
        call.cancel()
        repeated = await self.stub.Cancel(request, metadata=METADATA, timeout=1)
        self.assertEqual(protocol.CancelResponse.ALREADY_TERMINAL, repeated.state)

    async def test_superstep_limit_returns_resource_exhausted(self):
        """验证图执行步数耗尽映射为资源错误且释放活动运行。"""
        request = synthetic_request()
        request.superstep_budget = 1
        with self.assertRaises(grpc.aio.AioRpcError) as failure:
            await self.collect(request)
        self.assertEqual(grpc.StatusCode.RESOURCE_EXHAUSTED, failure.exception.code())
        self.assertEqual(0, len(self.service.active))

    async def test_unexpected_node_failure_is_sanitized_and_recovery_succeeds(self):
        """验证节点异常不泄露内部信息，失败后服务仍可执行后续请求。"""
        marker = "SYNTHETIC_PRIVATE_NODE_FAILURE"

        class FailingGraph:
            """提供抛出私有标记异常的图替身，用于核对 RPC 错误脱敏。"""

            async def astream(self, *args, **kwargs):
                """在流迭代开始时抛出带私有标记的异常，模拟节点执行故障。

                Args:
                    *args: 为兼容图调用签名接收的位置参数，故障替身不读取其值。
                    **kwargs: 为兼容图流接口接收的关键字参数，故障替身不读取其值。

                Yields:
                    仅为保持异步生成器签名设置的占位值；实际迭代会先抛出异常。

                Raises:
                    RuntimeError: 每次开始迭代时抛出含私有测试标记的节点故障。
                """
                raise RuntimeError(marker)
                yield {}

        original_graph = self.service.graph
        self.service.graph = FailingGraph()
        try:
            with self.assertLogs(level="INFO") as captured:
                with self.assertRaises(grpc.aio.AioRpcError) as failure:
                    await self.collect(synthetic_request("unexpected-failure"))
            self.assertEqual(grpc.StatusCode.INTERNAL, failure.exception.code())
            self.assertEqual("INTERNAL_DIAGNOSIS_FAILURE", failure.exception.details())
            self.assertNotIn(marker, failure.exception.details())
            self.assertNotIn(marker, "\n".join(captured.output))
            self.assertEqual(0, len(self.service.active))
        finally:
            self.service.graph = original_graph
        for sequence in range(5):
            events = await self.collect(synthetic_request(f"after-unexpected-{sequence}"))
            self.assertEqual(4, len(events))
        self.assertEqual(0, len(self.service.active))

    async def test_fault_injection_not_available_in_local_profile(self):
        """验证本地模式也不能使用仅测试模式允许的延迟注入。"""
        self.service.profile = "local"
        with self.assertRaises(grpc.aio.AioRpcError) as failure:
            await self.collect(synthetic_request(), METADATA + (("x-lisops-test-delay-ms", "2000"),))
        self.assertEqual(grpc.StatusCode.INVALID_ARGUMENT, failure.exception.code())

    async def test_rejected_headers_are_counted_without_untrusted_identity(self):
        """缺失、重复和全零追踪头均拒绝并计数，未验证的身份不进入日志。"""
        invalid = [(), METADATA + (("x-request-id", "duplicate"),),
                   (("traceparent", f"00-{'0' * 32}-1234567890abcdef-01"), METADATA[1]),
                   (("traceparent", f"00-{TRACE_ID}-{'0' * 16}-01"), METADATA[1])]
        for metadata in invalid:
            with self.assertRaises(grpc.aio.AioRpcError) as failure:
                await self.collect(synthetic_request(), metadata)
            self.assertEqual(grpc.StatusCode.INVALID_ARGUMENT, failure.exception.code())
        labels = {"service": "ai-service", "rpc": "Diagnose", "outcome": "rejected"}
        self.assertEqual(4, self.telemetry.registry.get_sample_value("lisops_ai_rpc_requests_total", labels))
        self.assertEqual(0, len(self.service.active))

    async def test_standard_span_preserves_parent_and_closes_stream(self):
        """实际 SDK span 继承上游身份并在流完成后结束，不泄露节点异常。"""
        exporter = InMemorySpanExporter()
        self.telemetry.provider.add_span_processor(SimpleSpanProcessor(exporter))
        await self.collect(synthetic_request())
        spans = exporter.get_finished_spans()
        self.assertEqual(1, len(spans))
        self.assertEqual(int(TRACE_ID, 16), spans[0].context.trace_id)
        self.assertEqual(int("1234567890abcdef", 16), spans[0].parent.span_id)
        self.assertEqual("Diagnose", spans[0].name)
        self.assertGreater(spans[0].end_time, spans[0].start_time)

    async def test_single_response_methods_measure_actual_duration(self):
        """健康与取消方法通过同一拦截器记录非零实际耗时。"""
        await self.stub.Health(protocol.HealthRequest(), metadata=METADATA, timeout=1)
        request = protocol.CancelRequest(diagnosis_id="d", run_id="r", request_id="synthetic-request")
        await self.stub.Cancel(request, metadata=METADATA, timeout=1)
        for method in ("Health", "Cancel"):
            labels = {"service": "ai-service", "rpc": method, "outcome": "success"}
            elapsed = self.telemetry.registry.get_sample_value("lisops_ai_rpc_duration_seconds_sum", labels)
            self.assertGreater(elapsed, 0)

    async def test_deadline_contract_still_rejects_unbounded_or_excessive_call(self):
        """标准拦截器仍拒绝缺失和超过各方法上限的调用期限。"""
        for timeout in (None, 4):
            with self.assertRaises(grpc.aio.AioRpcError) as failure:
                await self.stub.Health(protocol.HealthRequest(), metadata=METADATA, timeout=timeout)
            self.assertEqual("BOUNDED_DEADLINE_REQUIRED", failure.exception.details())

    async def test_cancelled_stream_ends_span_and_records_cancelled(self):
        """取消仍释放活动槽，完整流 span 结束且仅记录一次取消结果。"""
        exporter = InMemorySpanExporter()
        self.telemetry.provider.add_span_processor(SimpleSpanProcessor(exporter))
        call = self.stub.Diagnose(synthetic_request(), metadata=METADATA +
                                 (("x-lisops-test-delay-ms", "2000"),), timeout=5)
        await call.initial_metadata()
        call.cancel()
        await self.wait_active(0)
        deadline = asyncio.get_running_loop().time() + 1
        while not exporter.get_finished_spans() and asyncio.get_running_loop().time() < deadline:
            await asyncio.sleep(0.005)
        self.assertEqual(1, len(exporter.get_finished_spans()))
        labels = {"service": "ai-service", "rpc": "Diagnose", "outcome": "cancelled"}
        self.assertEqual(1, self.telemetry.registry.get_sample_value("lisops_ai_rpc_requests_total", labels))

    async def test_parallel_requests_keep_independent_standard_trace_context(self):
        """并发 RPC 使用各自上游上下文，ContextVar 不泄漏到其他调用。"""
        exporter = InMemorySpanExporter()
        self.telemetry.provider.add_span_processor(SimpleSpanProcessor(exporter))
        other_trace_id = "abcdef0123456789abcdef0123456789"
        second = synthetic_request("parallel-second")
        second.trace_id = other_trace_id
        other_metadata = (("traceparent", f"00-{other_trace_id}-1234567890abcdef-01"), METADATA[1])
        await asyncio.gather(self.collect(synthetic_request()), self.collect(second, other_metadata))
        self.assertEqual({int(TRACE_ID, 16), int(other_trace_id, 16)},
                         {span.context.trace_id for span in exporter.get_finished_spans()})


if __name__ == "__main__":
    unittest.main()
