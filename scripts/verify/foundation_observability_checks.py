"""关联真实 HTTP/RPC 日志，并从 VictoriaMetrics 回读应用指标。"""
from __future__ import annotations

from datetime import datetime
import json
import re
import secrets
import time
import urllib.parse
import urllib.request

from verify_infrastructure import VerificationFailure, write_json


# 断言验收条件成立，否则抛出可公开记录的固定失败原因。
def require(assertion, reason):
    if not assertion:
        raise VerificationFailure(reason)


JAVA_TARGETS = {"api-gateway": 18081, "control-plane": 18082, "agent-gateway": 18083,
                "task-worker": 18084, "control-plane-b": 18085}
LOG_FIELDS = {"timestamp", "level", "service", "serviceVersion", "environment", "event",
              "traceId", "spanId", "requestId", "outcome", "durationMs"}


# 过滤指标注释和空行，只保留实际样本行。
def samples(exposition):
    return [line for line in exposition.splitlines() if line and not line.startswith("#")]


# 按指标名及标签片段累计样本值，供调用前后增量对比。
def measurement(exposition, name, *labels):
    return sum(float(line.split()[1]) for line in samples(exposition)
               if line.split("{", 1)[0] == name and all(label in line for label in labels))


# 关联真实 HTTP/RPC 日志，并验证导出指标的增量、基数和落库回读。
class ObservabilityChecks:
    # 获取所有 Java 实例和 AI 服务的真实指标文本。
    def application_metrics(self):
        expositions = {name: self.prometheus(port) for name, port in JAVA_TARGETS.items()}
        status, encoded = self.http("http://127.0.0.1:50052/metrics")
        require(status == 200, "PYTHON_METRICS_UNAVAILABLE")
        expositions["ai-service"] = encoded.decode()
        return expositions

    # 发送带追踪的诊断，核对日志与指标后写入观测报告。
    def observability(self):
        before = self.application_metrics()
        traces = self.send_traced_diagnoses()
        after = self.application_metrics()
        increments = self.assert_metric_increments(before, after)
        correlation = self.assert_trace_logs(traces)
        counts = self.export_application_metrics(after)
        stored = self.assert_stored_metrics(after)
        report = {"status": "PASS", "correlatedCalls": len(correlation), "increments": increments,
                  "seriesPerInstance": counts, "applicationQuotaPerInstance": 400,
                  "fleetSeries": sum(counts.values()), "fleetQuota": 2000,
                  "victoriaMetricsReadback": stored, "traceReferences": correlation}
        write_json(self.report_dir / "observability-report.json", report)
        return report

    # 发送二十次独立追踪的合成诊断，记录预期的请求和父 span 标识。
    def send_traced_diagnoses(self):
        traces = []
        for sequence in range(20):
            trace_id, parent_span = secrets.token_hex(16), secrets.token_hex(8)
            request_id = "fixture-" + str(sequence) + "-" + self.run_id
            status, response = self.json_request("/foundation/ai/diagnose", {"caseType": "CPU", "delayMs": 0},
                port=18081, headers={"traceparent": f"00-{trace_id}-{parent_span}-01", "X-Request-Id": request_id})
            require(status == 200 and response["traceId"] == trace_id and response["requestId"] == request_id,
                    "HTTP_GRPC_TRACE_PROPAGATION_FAILED")
            require(response["data"]["capability"] == "SYNTHETIC_ONLY", "SYNTHETIC_CAPABILITY_NOT_EXPLICIT")
            traces.append({"traceId": trace_id, "requestId": request_id, "parentSpan": parent_span})
        return traces

    # 比较 HTTP、Java RPC 和 Python RPC 指标，要求成功调用次数准确递增。
    @staticmethod
    def assert_metric_increments(before, after):
        increments = {}
        for name in ("lisops_rpc_requests_total", "lisops_rpc_duration_seconds_count", "lisops_rpc_duration_seconds_sum"):
            change = sum(measurement(after[target], name, 'outcome="SUCCESS"')
                         - measurement(before[target], name, 'outcome="SUCCESS"')
                         for target in ("control-plane", "control-plane-b"))
            require(change == 20 if not name.endswith("_sum") else change >= 0, "JAVA_RPC_METRIC_INCREMENT_MISMATCH")
            increments[name] = change
        for name in ("lisops_ai_rpc_requests_total", "lisops_ai_rpc_duration_seconds_count", "lisops_ai_rpc_duration_seconds_sum"):
            change = measurement(after["ai-service"], name, 'rpc="Diagnose"', 'outcome="success"') \
                     - measurement(before["ai-service"], name, 'rpc="Diagnose"', 'outcome="success"')
            require(change == 20 if not name.endswith("_sum") else change >= 0, "PYTHON_RPC_METRIC_INCREMENT_MISMATCH")
            increments[name] = change
        for name in ("lisops_http_requests_total", "lisops_http_duration_seconds_count", "lisops_http_duration_seconds_sum"):
            labels = ('route="/foundation/ai/diagnose"', 'outcome="success"')
            change = measurement(after["api-gateway"], name, *labels) - measurement(before["api-gateway"], name, *labels)
            require(change == 20 if not name.endswith("_sum") else change >= 0, "HTTP_METRIC_INCREMENT_MISMATCH")
            increments[name] = change
        return increments

    # 刷新当前进程日志流并解析 JSON 事件，供逐跳追踪关联。
    def structured_events(self, name):
        _, stream, path = self.processes[name]
        stream.flush()
        events = []
        for line in path.read_text(encoding="utf-8", errors="strict").splitlines():
            if line.startswith("{"):
                events.append(json.loads(line))
        return events

    # 要求每次请求只经过一个控制面实例，并检查各跳使用不同 span。
    def assert_trace_logs(self, traces):
        targets = ("api-gateway", "control-plane", "control-plane-b", "ai-service")
        events = {name: self.structured_events(name) for name in targets}
        correlation = []
        for trace in traces:
            matching = {name: [event for event in records if event.get("traceId") == trace["traceId"]]
                        for name, records in events.items()}
            require(len(matching["api-gateway"]) == len(matching["ai-service"]) == 1,
                    "GATEWAY_OR_PYTHON_TRACE_EVENT_MISSING_OR_DUPLICATED")
            controls = matching["control-plane"] + matching["control-plane-b"]
            require(len(controls) == 1, "TRACE_NOT_ROUTED_TO_EXACTLY_ONE_CONTROL_PLANE")
            hops = matching["api-gateway"] + controls + matching["ai-service"]
            for event in hops:
                self.assert_log_event(event, trace, self.fixture_environment)
            spans = [event["spanId"] for event in hops]
            require(len(set(spans + [trace["parentSpan"]])) == 4, "TRACE_SPAN_NOT_UNIQUE_PER_HOP")
            selected = "control-plane" if matching["control-plane"] else "control-plane-b"
            correlation.append({"traceId": trace["traceId"], "requestId": trace["requestId"],
                                "controlPlane": selected, "hopSpans": spans,
                                "durationMs": [event["durationMs"] for event in hops]})
        return correlation

    # 校验结构化日志必填字段、环境、请求关联、耗时和 UTC 时间。
    @staticmethod
    def assert_log_event(event, trace, expected_environment):
        require(LOG_FIELDS <= event.keys(), "STRUCTURED_LOG_REQUIRED_FIELDS_MISSING")
        require(event["environment"] == expected_environment, "STRUCTURED_LOG_ENVIRONMENT_MISMATCH")
        require(event["requestId"] == trace["requestId"] and event["outcome"] == "success",
                "STRUCTURED_LOG_REQUEST_OR_OUTCOME_MISMATCH")
        require(re.fullmatch("[0-9a-f]{16}", event["spanId"]) is not None, "STRUCTURED_LOG_SPAN_INVALID")
        require(isinstance(event["durationMs"], (int, float)) and event["durationMs"] >= 0,
                "STRUCTURED_LOG_DURATION_INVALID")
        stamp = datetime.fromisoformat(event["timestamp"].replace("Z", "+00:00"))
        require(stamp.utcoffset() is not None and stamp.utcoffset().total_seconds() == 0,
                "STRUCTURED_LOG_TIMESTAMP_NOT_UTC")
        require(all(event[field] for field in ("level", "service", "serviceVersion", "environment", "event")),
                "STRUCTURED_LOG_EMPTY_REQUIRED_FIELD")

    # 限制实例与全局时间序列基数，再加本次环境标签导入 VictoriaMetrics。
    def export_application_metrics(self, expositions):
        counts, exported = {}, []
        timestamp = int(time.time() * 1000) - 60000
        for name, exposition in expositions.items():
            instance_samples = samples(exposition)
            require(len(instance_samples) <= 400, "APPLICATION_METRIC_SERIES_BUDGET_EXCEEDED")
            require(not re.search(r'(hostId|userId|traceId|requestId|runId|rawUrl)=', exposition),
                    "UNBOUNDED_APPLICATION_METRIC_LABEL")
            counts[name] = len(instance_samples)
            target = f'instance="{name}",environment="{self.fixture_environment}"'
            for line in instance_samples:
                metric, reading = line.split()[:2]
                marked = metric.replace("{", "{" + target + ",", 1) if "{" in metric else metric + "{" + target + "}"
                exported.append(f"{marked} {reading} {timestamp}")
        require(sum(counts.values()) <= 2000, "APPLICATION_FLEET_METRIC_BUDGET_EXCEEDED")
        request = urllib.request.Request("http://127.0.0.1:18428/api/v1/import/prometheus",
                                         data=("\n".join(exported) + "\n").encode())
        with urllib.request.urlopen(request, timeout=3) as response:
            require(response.status in (200, 204), "APPLICATION_METRIC_EXPORT_FAILED")
        return counts

    # 查询单一指标值，结果不是唯一序列时返回空值供等待逻辑判断。
    def vm_scalar(self, expression):
        status, body = self.http("http://127.0.0.1:18428/api/v1/query?nocache=1&query=" + urllib.parse.quote(expression))
        require(status == 200, "VM_APPLICATION_QUERY_FAILED")
        readings = json.loads(body)["data"]["result"]
        return float(readings[0]["value"][1]) if len(readings) == 1 else None

    # 将数据库查询结果与应用原始指标对比，验证实际存储而非只验证导出文本。
    def assert_stored_metrics(self, expositions):
        readings = {}
        for metric, targets, label in (
            ("lisops_rpc_requests_total", ("control-plane", "control-plane-b"), 'outcome="SUCCESS"'),
            ("lisops_rpc_duration_seconds_count", ("control-plane", "control-plane-b"), 'outcome="SUCCESS"'),
            ("lisops_rpc_duration_seconds_sum", ("control-plane", "control-plane-b"), 'outcome="SUCCESS"'),
            ("lisops_ai_rpc_requests_total", ("ai-service",), 'rpc="Diagnose",outcome="success"'),
            ("lisops_ai_rpc_duration_seconds_sum", ("ai-service",), 'rpc="Diagnose",outcome="success"')):
            expected = sum(measurement(expositions[target], metric, *label.split(",")) for target in targets)
            expression = f'sum({metric}{{environment="{self.fixture_environment}",{label}}})'
            self.wait_for(lambda: self.vm_scalar(expression) is not None, 15)
            actual = self.vm_scalar(expression)
            require(abs(actual - expected) <= max(1e-9, abs(expected) * 1e-9), "VM_APPLICATION_READBACK_MISMATCH")
            readings[metric] = {"expected": expected, "actual": actual}
        return readings
