"""AI 基础能力的配置、LangGraph 与异步 gRPC 回归测试入口。"""
import asyncio
import importlib.metadata
import json
import unittest
from unittest.mock import patch

import grpc
from langgraph.errors import GraphRecursionError
from langgraph.graph import START, StateGraph

from lisops.ai.v1 import diagnosis_pb2 as protocol
from lisops.ai.v1.diagnosis_pb2_grpc import DiagnosisServiceStub, add_DiagnosisServiceServicer_to_server
from lisops_ai.configuration import ServerConfiguration, configuration_from_environment
from lisops_ai.rpc.diagnostic_service import DiagnosticService
from lisops_ai.runtime.server import build_server
from lisops_ai.runtime.telemetry import RpcTelemetry, RpcTrace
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
            _, service = build_server(configuration)
        self.assertEqual("test", service.profile)
        with self.assertLogs("lisops.ai", level="INFO") as captured:
            service.telemetry.log_startup()
            service.telemetry.record("Diagnose", "success", 0.01, RpcTrace.child(TRACE_ID, "synthetic-request"))
        log_entries = [json.loads(record.getMessage()) for record in captured.records]
        self.assertEqual(["service.started", "diagnosis.rpc.completed"], [entry["event"] for entry in log_entries])
        self.assertTrue(all(entry["environment"] == "g02-runtime" for entry in log_entries))


class RpcTests(unittest.IsolatedAsyncioTestCase):
    """通过真实异步 gRPC 通道验证诊断流、输入拒绝、取消与资源释放。"""

    async def asyncSetUp(self):
        """为每个用例创建独立的本地 gRPC 服务与客户端通道。"""
        self.telemetry = RpcTelemetry("test")
        self.service = DiagnosticService("test", self.telemetry, None)
        self.server = grpc.aio.server(options=(("grpc.max_receive_message_length", 65536),))
        add_DiagnosisServiceServicer_to_server(self.service, self.server)
        port = self.server.add_insecure_port("127.0.0.1:0")
        await self.server.start()
        self.channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.stub = DiagnosisServiceStub(self.channel)

    async def asyncTearDown(self):
        """关闭本用例创建的通道和服务，避免后台任务或监听泄漏。"""
        await self.channel.close()
        await self.server.stop(0)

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


if __name__ == "__main__":
    unittest.main()
