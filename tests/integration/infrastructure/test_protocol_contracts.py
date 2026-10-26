"""基础设施检查器回归测试：验证发布尝试身份边界及错误报告脱敏。"""

from __future__ import annotations

import json
import contextlib
import io
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch

from common import CheckFailure, Context, digest, load_env
from rabbitmq import confirmed_publish


# 覆盖确认、退回事件的关联与路由结果判定。
class PublishProtocolTests(unittest.TestCase):
    # 创建带私有占位配置的独立检查上下文。
    def context(self):
        return Context({"RABBITMQ_DEFAULT_USER": "fixture-user",
                        "RABBITMQ_DEFAULT_PASS": "private-password"},
                       "lisops-verify-unit001", "attempt-test", "prepare", {})

    # 构建可控制回调顺序的 AMQP 适配器替身。
    def fake_pika(self, behavior):
        module = types.SimpleNamespace()
        module.ConnectionParameters = lambda **kwargs: kwargs
        module.PlainCredentials = lambda *args: args
        module.BasicProperties = lambda **kwargs: types.SimpleNamespace(**kwargs)

        # 模拟单个发布信道及其退回和确认回调。
        class Channel:
            # 保存退回监听器以供模拟发布时触发。
            def add_on_return_callback(self, callback):
                self.returned = callback

            # 兼容生产适配器的信道关闭注册接口，本夹具不模拟信道关闭。
            def add_on_close_callback(self, callback):
                pass

            # 拒绝不符合真实适配器签名的调用，随后由准确签名的替身替换。
            def confirm_delivery(self, callback, ack_nack_callback=None):
                raise AssertionError("wrong test adapter call signature")

            # 按用例选择正常路由或退回，再触发同信道确认。
            def basic_publish(self, **kwargs):
                properties = kwargs["properties"]
                if behavior != "routed":
                    if behavior == "wrong-attempt":
                        properties.headers = {"publishAttemptId": "another-attempt"}
                    self.returned(self, types.SimpleNamespace(reply_code=312), properties, kwargs["body"])
                self.confirmation(types.SimpleNamespace(method=types.SimpleNamespace(
                    NAME="Basic.Ack", delivery_tag=1, multiple=False)))

        # 对齐 pika 公开签名：确认回调在前，就绪回调使用关键字参数。
        # 按真实 pika 参数顺序注册确认回调并通知信道就绪。
        def confirm(channel, ack_nack_callback, callback=None):
            channel.confirmation = ack_nack_callback
            callback(None)

        Channel.confirm_delivery = confirm

        # 模拟驱动发布回调的连接与事件循环。
        class Connection:
            # 保存连接回调和初始打开状态。
            def __init__(self, parameters, on_open_callback, on_open_error_callback, on_close_callback):
                self.opened = on_open_callback
                self.closed = on_close_callback
                self.is_open = True
                self.ioloop = self

            # 创建替身信道并立即通知调用方就绪。
            def channel(self, on_open_callback):
                on_open_callback(Channel())

            # 保留定时器接口；同步夹具不触发超时。
            def call_later(self, delay, callback):
                pass

            # 启动模拟事件循环并触发连接打开。
            def start(self):
                self.opened(self)

            # 幂等关闭模拟连接并触发关闭回调。
            def close(self):
                if self.is_open:
                    self.is_open = False
                    self.closed(self, None)

            # 兼容事件循环停止接口，同步夹具无需额外调度。
            def stop(self):
                pass

        module.SelectConnection = Connection
        return module

    # 确认同次发布即使收到 Ack，发生 Return 后仍判定未路由。
    def test_same_attempt_return_and_ack_remains_unroutable(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("returned")}):
            result = confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertTrue(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Return", "Basic.Ack"])
        self.assertEqual(result["events"][0]["publish_attempt_id"], result["attempt"])
        self.assertNotIn("private-password", json.dumps(ctx.results))

    # 确认相同事件 ID 不能掩盖不同发布尝试的退回。
    def test_matching_event_id_does_not_hide_wrong_attempt(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("wrong-attempt")}):
            with self.assertRaises(CheckFailure):
                confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertFalse(ctx.results[-1]["passed"])

    # 确认正常路由只记录确认且无退回。
    def test_normal_route_ack_has_no_return(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("routed")}):
            result = confirmed_publish(ctx, "fixture", "bound", "stable-event")
        self.assertFalse(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Ack"])


# 覆盖配置字面量读取、报告身份隔离及异常脱敏。
class ConfigurationTests(unittest.TestCase):
    # 确认配置保留等号和引号内井号且不展开环境变量。
    def test_env_preserves_equals_and_quoted_hash_without_expansion(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "private.env"
            path.write_text('PASSWORD="value=with#symbols"\nOTHER=$PASSWORD\n', encoding="utf-8")
            self.assertEqual(load_env(path), {"PASSWORD": "value=with#symbols", "OTHER": "$PASSWORD"})

    # 确认失败断言仅记录显式证据，不泄漏上下文秘密。
    def test_failed_assertion_records_only_explicit_evidence(self):
        context = Context({"PASSWORD": "must-stay-private"}, "lisops-verify-unit001", "id", "probe", {})
        with self.assertRaises(CheckFailure):
            context.check("service", "rejected", False, payload_sha256=digest("fixture"))
        self.assertNotIn("must-stay-private", json.dumps(context.results))
        self.assertFalse(context.results[0]["passed"])

    # 确认命令行入口拒绝覆盖其它隔离运行的报告。
    def test_cli_does_not_overwrite_another_runs_report(self):
        import check_services

        with tempfile.TemporaryDirectory() as temporary:
            report = Path(temporary) / "report.json"
            original = '{"project":"lisops-another","run_id":"other","invocations":[]}'
            report.write_text(original, encoding="utf-8")
            arguments = ["check_services.py", "--env-file", str(Path(temporary) / "absent.env"),
                         "--project", "lisops-verify-unit001", "--run-id", "this-run",
                         "--report", str(report), "--mode", "probe", "--services", "postgres"]
            with patch.object(sys, "argv", arguments), contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(check_services.main(), 2)
            self.assertEqual(report.read_text(encoding="utf-8"), original)

    # 确认异常消息中的秘密不会进入报告或标准输出。
    def test_cli_redacts_exception_text(self):
        import check_services

        with tempfile.TemporaryDirectory() as temporary:
            env_file = Path(temporary) / "private.env"
            env_file.write_text("POSTGRES_PASSWORD=never-publish-this\n", encoding="utf-8")
            report = Path(temporary) / "report.json"
            arguments = ["check_services.py", "--env-file", str(env_file), "--project", "lisops-verify-unit001",
                         "--run-id", "this-run", "--report", str(report), "--mode", "probe",
                         "--services", "postgres"]

            # 模拟带秘密的底层异常，验证入口只公开异常类型。
            def failed_operation(ctx):
                raise RuntimeError("connection password=" + ctx.env["POSTGRES_PASSWORD"])

            output = io.StringIO()
            with patch.object(sys, "argv", arguments), patch.dict(check_services.CHECKS,
                    {"postgres": failed_operation}), contextlib.redirect_stdout(output):
                self.assertEqual(check_services.main(), 1)
            self.assertNotIn("never-publish-this", report.read_text(encoding="utf-8") + output.getvalue())
            evidence = json.loads(report.read_text(encoding="utf-8"))["invocations"][0]["checks"][0]
            self.assertEqual(evidence["evidence"], {"error_type": "RuntimeError"})


if __name__ == "__main__":
    unittest.main()
