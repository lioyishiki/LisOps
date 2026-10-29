"""标准 HTTP、指标、日志与工作负载身份边界的必要回归。"""
import asyncio
import json
import logging
import socket
import unittest
from io import StringIO
from unittest.mock import AsyncMock

import grpc
import uvicorn
from prometheus_client.parser import text_string_to_metric_families
from pythonjsonlogger.json import JsonFormatter
from starlette.testclient import TestClient

from lisops_ai.observability.telemetry import RpcTelemetry
from lisops_ai.observability.tracing import RpcTrace
from lisops_ai.rpc.diagnostic_service import DiagnosticService
from lisops_ai.rpc.request_validation import validated_trace
from lisops_ai.runtime.probes import runtime_app
from lisops_ai.runtime.server import _serve_transports


class RuntimeHttpTests(unittest.TestCase):
    """通过实际 ASGI 客户端验证探测合同与标准 exposition。"""

    def setUp(self):
        """创建隔离注册表与本次用例的合成服务。"""
        self.telemetry = RpcTelemetry("test")
        self.service = DiagnosticService("test")

    def tearDown(self):
        """结束当前用例 SDK 资源。"""
        self.telemetry.close()

    def test_health_capacity_and_test_only_route(self):
        """保留容量就绪、存活、未知路径和测试专用路由合同。"""
        with TestClient(runtime_app(self.service, self.telemetry)) as client:
            self.assertEqual({"status": "UP", "capability": "SYNTHETIC_ONLY"}, client.get("/readyz").json())
            self.service.terminal = {("d", str(index)) for index in range(1024)}
            self.assertEqual(503, client.get("/readyz").status_code)
            self.assertEqual(200, client.get("/livez").status_code)
            self.assertEqual({"active": 0, "cancelled": 0}, client.get("/__test/active").json())
            self.assertEqual({"code": "NOT_FOUND"}, client.get("/missing").json())
        self.service.profile = "local"
        with TestClient(runtime_app(self.service, self.telemetry)) as client:
            self.assertEqual(404, client.get("/__test/active").status_code)

    def test_standard_metrics_exposition_is_parseable_and_low_cardinality(self):
        """由官方解析器读取指标，确认请求身份未变成标签或输出内容。"""
        trace = RpcTrace("a" * 32, "private-request", "b" * 16)
        self.telemetry.record("Health", "success", 0.125, trace)
        with TestClient(runtime_app(self.service, self.telemetry)) as client:
            response = client.get("/metrics")
        self.assertTrue(response.headers["content-type"].startswith("text/plain; version=0.0.4"))
        samples = [sample for family in text_string_to_metric_families(response.text) for sample in family.samples]
        count = next(sample for sample in samples if sample.name == "lisops_ai_rpc_requests_total")
        self.assertEqual({"service": "ai-service", "rpc": "Health", "outcome": "success"}, count.labels)
        self.assertEqual(1, count.value)
        self.assertNotIn("private-request", response.text)

    def test_json_logger_formats_common_fields_and_escaped_request_id(self):
        """成熟日志格式化器正确转义引号，公共字段仅由遥测出口定义。"""
        output = StringIO()
        handler = logging.StreamHandler(output)
        handler.setFormatter(JsonFormatter())
        logger = logging.getLogger("lisops.ai")
        previous_level = logger.level
        logger.setLevel(logging.INFO)
        logger.addHandler(handler)
        try:
            self.telemetry.record("Health", "success", 0.1, RpcTrace("a" * 32, 'request"id', "b" * 16))
        finally:
            logger.removeHandler(handler)
            logger.setLevel(previous_level)
        entry = json.loads(output.getvalue())
        self.assertEqual('request"id', entry["requestId"])
        self.assertEqual("test", entry["environment"])
        self.assertEqual("diagnosis.rpc.completed", entry["event"])


class TransportLifecycleTests(unittest.IsolatedAsyncioTestCase):
    """验证实际 Uvicorn 监听与同进程 gRPC 生命周期协调。"""

    async def test_cancellation_closes_runtime_listener_and_tasks(self):
        """关闭组合传输后，HTTP 监听端口可立即重新绑定。"""
        telemetry = RpcTelemetry("test")
        service = DiagnosticService("test")
        server = AsyncMock()
        server.wait_for_termination.side_effect = asyncio.Event().wait
        runtime = uvicorn.Server(uvicorn.Config(runtime_app(service, telemetry), log_config=None, access_log=False))
        try:
            with socket.create_server(("127.0.0.1", 0)) as listener:
                port = listener.getsockname()[1]
                combined = asyncio.create_task(_serve_transports(server, runtime, listener, telemetry))
                deadline = asyncio.get_running_loop().time() + 2
                while not runtime.started and not combined.done() and asyncio.get_running_loop().time() < deadline:
                    await asyncio.sleep(0.005)
                self.assertTrue(runtime.started)
                combined.cancel()
                with self.assertRaises(asyncio.CancelledError):
                    await asyncio.wait_for(combined, 2)
            with socket.create_server(("127.0.0.1", port)):
                pass
        finally:
            telemetry.close()

    async def test_workload_identity_check_precedes_trace_processing(self):
        """未认证和不同工作负载均保持原有 PERMISSION_DENIED 边界。"""
        for names in ([], [b"another-service"]):
            context = AsyncMock()
            context.auth_context = lambda: {"x509_common_name": names}
            context.abort.side_effect = RuntimeError("boundary-rejected")
            with self.assertRaisesRegex(RuntimeError, "boundary-rejected"):
                await validated_trace(context, "lisops-control-plane")
            context.abort.assert_awaited_once_with(grpc.StatusCode.PERMISSION_DENIED, "WORKLOAD_IDENTITY_REQUIRED")
