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


class PublishProtocolTests(unittest.TestCase):
    """覆盖确认、退回事件的关联与路由结果判定。"""

    def context(self):
        """创建带私有占位配置的独立检查上下文。

        Returns:
            使用固定合成凭据和独立测试身份的 Context。
        """
        return Context({"RABBITMQ_DEFAULT_USER": "fixture-user",
                        "RABBITMQ_DEFAULT_PASS": "private-password"},
                       "lisops-verify-unit001", "attempt-test", "prepare", {})

    def fake_pika(self, behavior):
        """构建可控制回调顺序的 AMQP 适配器替身。

        Args:
            behavior: 选择正常路由、正常退回或错误发布尝试关联的模拟行为。

        Returns:
            具有测试所需 pika 构造器和连接接口的 SimpleNamespace 替身。
        """
        module = types.SimpleNamespace()
        module.ConnectionParameters = lambda **kwargs: kwargs
        module.PlainCredentials = lambda *args: args
        module.BasicProperties = lambda **kwargs: types.SimpleNamespace(**kwargs)

        class Channel:
            """模拟单个发布信道及其退回和确认回调。"""

            def add_on_return_callback(self, callback):
                """保存退回监听器以供模拟发布时触发。

                Args:
                    callback: 模拟消息退回时需要触发的监听函数。
                """
                self.returned = callback

            def add_on_close_callback(self, callback):
                """兼容生产适配器的信道关闭注册接口，本夹具不模拟信道关闭。

                Args:
                    callback: 为兼容 pika 注册签名接收的关闭监听器；本夹具不触发它。
                """
                pass

            def confirm_delivery(self, callback, ack_nack_callback=None):
                """拒绝不符合真实适配器签名的调用，随后由准确签名的替身替换。

                Args:
                    callback: 旧错误签名的位置参数，仅用于确保调用必须被真实签名替换。
                    ack_nack_callback: 错误签名的兼容占位参数，不会执行。

                Raises:
                    AssertionError: 错误签名被实际调用，说明测试适配器没有正确替换确认入口。
                """
                raise AssertionError("wrong test adapter call signature")

            def basic_publish(self, **kwargs):
                """按用例选择正常路由或退回，再触发同信道确认。

                Args:
                    **kwargs: 模拟发布参数，读取 properties 中的尝试身份和 body 负载。
                """
                properties = kwargs["properties"]
                if behavior != "routed":
                    if behavior == "wrong-attempt":
                        properties.headers = {"publishAttemptId": "another-attempt"}
                    self.returned(self, types.SimpleNamespace(reply_code=312), properties, kwargs["body"])
                self.confirmation(types.SimpleNamespace(method=types.SimpleNamespace(
                    NAME="Basic.Ack", delivery_tag=1, multiple=False)))

        # 对齐 pika 公开签名：确认回调在前，就绪回调使用关键字参数。
        def confirm(channel, ack_nack_callback, callback=None):
            """按真实 pika 参数顺序注册确认回调并通知信道就绪。

            Args:
                channel: 需要保存确认监听器的 Channel 替身。
                ack_nack_callback: 接收本次发布确认帧的回调。
                callback: 确认模式就绪回调，夹具以 None 帧立即调用。
            """
            channel.confirmation = ack_nack_callback
            callback(None)

        Channel.confirm_delivery = confirm

        class Connection:
            """模拟驱动发布回调的连接与事件循环。"""

            def __init__(self, parameters, on_open_callback, on_open_error_callback, on_close_callback):
                """保存连接回调和初始打开状态。

                Args:
                    parameters: 兼容 pika 构造器的连接参数，本替身不读取。
                    on_open_callback: start 时触发的连接打开回调。
                    on_open_error_callback: 为兼容真实构造器保留的打开失败回调，本夹具不触发。
                    on_close_callback: close 时触发的连接关闭回调。
                """
                self.opened = on_open_callback
                self.closed = on_close_callback
                self.is_open = True
                self.ioloop = self

            def channel(self, on_open_callback):
                """创建替身信道并立即通知调用方就绪。

                Args:
                    on_open_callback: 接收新 Channel 替身的信道打开回调。
                """
                on_open_callback(Channel())

            def call_later(self, delay, callback):
                """保留定时器接口；同步夹具不触发超时。

                Args:
                    delay: 为兼容事件循环接收的延迟秒数，本同步夹具不调度计时器。
                    callback: 为兼容接口接收的定时回调，本同步夹具不执行。
                """
                pass

            def start(self):
                """启动模拟事件循环并触发连接打开。"""
                self.opened(self)

            def close(self):
                """幂等关闭模拟连接并触发关闭回调。"""
                if self.is_open:
                    self.is_open = False
                    self.closed(self, None)

            def stop(self):
                """兼容事件循环停止接口，同步夹具无需额外调度。"""
                pass

        module.SelectConnection = Connection
        return module

    def test_same_attempt_return_and_ack_remains_unroutable(self):
        """确认同次发布即使收到 Ack，发生 Return 后仍判定未路由。"""
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("returned")}):
            result = confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertTrue(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Return", "Basic.Ack"])
        self.assertEqual(result["events"][0]["publish_attempt_id"], result["attempt"])
        self.assertNotIn("private-password", json.dumps(ctx.results))

    def test_matching_event_id_does_not_hide_wrong_attempt(self):
        """确认相同事件 ID 不能掩盖不同发布尝试的退回。"""
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("wrong-attempt")}):
            with self.assertRaises(CheckFailure):
                confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertFalse(ctx.results[-1]["passed"])

    def test_normal_route_ack_has_no_return(self):
        """确认正常路由只记录确认且无退回。"""
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("routed")}):
            result = confirmed_publish(ctx, "fixture", "bound", "stable-event")
        self.assertFalse(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Ack"])


class ConfigurationTests(unittest.TestCase):
    """覆盖配置字面量读取、报告身份隔离及异常脱敏。"""

    def test_env_preserves_equals_and_quoted_hash_without_expansion(self):
        """确认配置保留等号和引号内井号且不展开环境变量。"""
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "private.env"
            path.write_text('PASSWORD="value=with#symbols"\nOTHER=$PASSWORD\n', encoding="utf-8")
            self.assertEqual(load_env(path), {"PASSWORD": "value=with#symbols", "OTHER": "$PASSWORD"})

    def test_failed_assertion_records_only_explicit_evidence(self):
        """确认失败断言仅记录显式证据，不泄漏上下文秘密。"""
        context = Context({"PASSWORD": "must-stay-private"}, "lisops-verify-unit001", "id", "probe", {})
        with self.assertRaises(CheckFailure):
            context.check("service", "rejected", False, payload_sha256=digest("fixture"))
        self.assertNotIn("must-stay-private", json.dumps(context.results))
        self.assertFalse(context.results[0]["passed"])

    def test_cli_does_not_overwrite_another_runs_report(self):
        """确认命令行入口拒绝覆盖其它隔离运行的报告。"""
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

    def test_cli_redacts_exception_text(self):
        """确认异常消息中的秘密不会进入报告或标准输出。"""
        import check_services

        with tempfile.TemporaryDirectory() as temporary:
            env_file = Path(temporary) / "private.env"
            env_file.write_text("POSTGRES_PASSWORD=never-publish-this\n", encoding="utf-8")
            report = Path(temporary) / "report.json"
            arguments = ["check_services.py", "--env-file", str(env_file), "--project", "lisops-verify-unit001",
                         "--run-id", "this-run", "--report", str(report), "--mode", "probe",
                         "--services", "postgres"]

            def failed_operation(ctx):
                """模拟带秘密的底层异常，验证入口只公开异常类型。

                Args:
                    ctx: 包含本次隔离项目、运行模式、私有配置和断言记录的 Context。

                Raises:
                    RuntimeError: 始终抛出含上下文秘密的模拟连接异常，验证入口仅报告异常类型。
                """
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
