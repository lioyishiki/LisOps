"""Regression tests for redaction and publish-attempt identity boundaries."""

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
    def context(self):
        return Context({"RABBITMQ_DEFAULT_USER": "fixture-user",
                        "RABBITMQ_DEFAULT_PASS": "private-password"},
                       "lisops-verify-unit001", "attempt-test", "prepare", {})

    def fake_pika(self, behavior):
        module = types.SimpleNamespace()
        module.ConnectionParameters = lambda **kwargs: kwargs
        module.PlainCredentials = lambda *args: args
        module.BasicProperties = lambda **kwargs: types.SimpleNamespace(**kwargs)

        class Channel:
            def add_on_return_callback(self, callback):
                self.returned = callback

            def add_on_close_callback(self, callback):
                pass

            def confirm_delivery(self, callback, ack_nack_callback=None):
                raise AssertionError("wrong test adapter call signature")

            def basic_publish(self, **kwargs):
                properties = kwargs["properties"]
                if behavior != "routed":
                    if behavior == "wrong-attempt":
                        properties.headers = {"publishAttemptId": "another-attempt"}
                    self.returned(self, types.SimpleNamespace(reply_code=312), properties, kwargs["body"])
                self.confirmation(types.SimpleNamespace(method=types.SimpleNamespace(
                    NAME="Basic.Ack", delivery_tag=1, multiple=False)))

        # Match pika's public signature: confirm callback first, ready callback by keyword.
        def confirm(channel, ack_nack_callback, callback=None):
            channel.confirmation = ack_nack_callback
            callback(None)

        Channel.confirm_delivery = confirm

        class Connection:
            def __init__(self, parameters, on_open_callback, on_open_error_callback, on_close_callback):
                self.opened = on_open_callback
                self.closed = on_close_callback
                self.is_open = True
                self.ioloop = self

            def channel(self, on_open_callback):
                on_open_callback(Channel())

            def call_later(self, delay, callback):
                pass

            def start(self):
                self.opened(self)

            def close(self):
                if self.is_open:
                    self.is_open = False
                    self.closed(self, None)

            def stop(self):
                pass

        module.SelectConnection = Connection
        return module

    def test_same_attempt_return_and_ack_remains_unroutable(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("returned")}):
            result = confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertTrue(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Return", "Basic.Ack"])
        self.assertEqual(result["events"][0]["publish_attempt_id"], result["attempt"])
        self.assertNotIn("private-password", json.dumps(ctx.results))

    def test_matching_event_id_does_not_hide_wrong_attempt(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("wrong-attempt")}):
            with self.assertRaises(CheckFailure):
                confirmed_publish(ctx, "fixture", "missing", "stable-event")
        self.assertFalse(ctx.results[-1]["passed"])

    def test_normal_route_ack_has_no_return(self):
        ctx = self.context()
        with patch.dict(sys.modules, {"pika": self.fake_pika("routed")}):
            result = confirmed_publish(ctx, "fixture", "bound", "stable-event")
        self.assertFalse(result["returned"])
        self.assertEqual([event["method"] for event in result["events"]], ["Basic.Ack"])


class ConfigurationTests(unittest.TestCase):
    def test_env_preserves_equals_and_quoted_hash_without_expansion(self):
        with tempfile.TemporaryDirectory() as temporary:
            path = Path(temporary) / "private.env"
            path.write_text('PASSWORD="value=with#symbols"\nOTHER=$PASSWORD\n', encoding="utf-8")
            self.assertEqual(load_env(path), {"PASSWORD": "value=with#symbols", "OTHER": "$PASSWORD"})

    def test_failed_assertion_records_only_explicit_evidence(self):
        context = Context({"PASSWORD": "must-stay-private"}, "lisops-verify-unit001", "id", "probe", {})
        with self.assertRaises(CheckFailure):
            context.check("service", "rejected", False, payload_sha256=digest("fixture"))
        self.assertNotIn("must-stay-private", json.dumps(context.results))
        self.assertFalse(context.results[0]["passed"])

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

    def test_cli_redacts_exception_text(self):
        import check_services

        with tempfile.TemporaryDirectory() as temporary:
            env_file = Path(temporary) / "private.env"
            env_file.write_text("POSTGRES_PASSWORD=never-publish-this\n", encoding="utf-8")
            report = Path(temporary) / "report.json"
            arguments = ["check_services.py", "--env-file", str(env_file), "--project", "lisops-verify-unit001",
                         "--run-id", "this-run", "--report", str(report), "--mode", "probe",
                         "--services", "postgres"]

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
