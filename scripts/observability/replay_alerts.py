"""以真实十五秒时钟重放指标、受控查询和阈值事件，不能用历史导入伪装实时告警通过。"""

from __future__ import annotations

import argparse
import json
import subprocess
import time
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone
from pathlib import Path

from fixture_support import FixtureError, api_payload, digest, docker_fixture, exchange_request, fixture_endpoint, isolated_config, json_exchange, loopback_endpoint, valid_entity_id
from load_metric_fixture import read_originals

METRIC = "lisops_host_cpu_utilization_percent_v1"
SCENARIOS = {
    "normal": {"values": [60] * 14, "thresholdAlerts": 0, "noDataAlerts": 0},
    "threshold_boundary": {"values": [80] * 14 + [90] * 14 + [60] * 10, "thresholdAlerts": 1, "noDataAlerts": 0},
    "short_spike": {"values": [90] * 11 + [60] * 10, "thresholdAlerts": 0, "noDataAlerts": 0},
    "gap": {"values": [90] * 4 + [60] * 10, "gapBefore": 4, "thresholdAlerts": 0, "noDataAlerts": 1},
    "restart": {"values": [90] * 6 + [90] * 14 + [60] * 10, "restartBefore": 6, "thresholdAlerts": 1, "noDataAlerts": 0},
    "duplicate": {"values": [90] * 14 + [60] * 10, "duplicate": True, "thresholdAlerts": 1, "noDataAlerts": 0},
}


class BrowserApi:
    """复用外部登录会话和 CSRF 头访问公开 Java API，不自动创建账户或放宽鉴权。"""

    def __init__(self, configuration: dict):
        """保存外部会话和已验证回环地址。

        Args:
            configuration: 含 browserEndpoint/browserHeaders 的私有配置。
        Raises:
            FixtureError: 根地址不符合本机隔离要求。
        """
        self.endpoint = loopback_endpoint(configuration["browserEndpoint"])
        self.headers = configuration["browserHeaders"]

    def request(self, path: str, body: dict | None = None, method: str = "GET"):
        """真实访问 API 并强制核验业务成功信封。

        Args:
            path: 工具固定的相对路由。
            body: 受控业务请求。
            method: 固定 GET、POST 或 PUT。
        Returns:
            实际成功响应的业务载荷。
        Raises:
            FixtureError: HTTP 或业务 API 拒绝。
        """
        encoded = None if body is None else json.dumps(body, separators=(",", ":"), allow_nan=False).encode()
        request = urllib.request.Request(self.endpoint + path, data=encoded, method=method,
                                         headers={"Content-Type": "application/json", **self.headers})
        return api_payload(json.loads(exchange_request(request)))


def iso(timestamp: int) -> str:
    """转换真实 UTC 毫秒用于受控查询。

    Args:
        timestamp: 真实采样毫秒。
    Returns:
        带 UTC 时区的毫秒文本。
    """
    return datetime.fromtimestamp(timestamp / 1000, timezone.utc).isoformat(timespec="milliseconds")


def create_rule(api: BrowserApi, identity: dict, case: str) -> dict:
    """通过真实 Java 写入动作创建专属回放规则。

    Args:
        api: 已登录公开 API。
        identity: 独占 fixture 主机和探针。
        case: 固定场景名称。
    Returns:
        平台实际返回的规则和版本。
    Raises:
        FixtureError: 写权限、主机范围或登记校验不通过。
    """
    return api.request("/api/v1/alert-rules", {"hostId": identity["hostId"], "agentId": identity["agentId"],
        "name": "fixture_" + case + "_" + uuid.uuid4().hex[:8], "metric": METRIC, "dimensions": {},
        "triggerOperator": "GT", "triggerThreshold": 80, "recoveryOperator": "LT", "recoveryThreshold": 70,
        "severity": "WARNING", "enabled": True, "version": 1}, "POST")


def upload(configuration: dict, sample: dict, born: float) -> None:
    """经 PG 预留、真实 VM 原点和确认 CAS 重传，不接受 RETRY 作为成功。

    Args:
        configuration: 外部当前机器上下文及令牌。
        sample: 稳定点身份和原数值。
        born: 实际采样单调时钟。
    Raises:
        FixtureError: 永久拒绝、身份变化或三十秒内不能确认。
    """
    deadline = born + 30
    while True:
        sample["sampleAgeMs"] = max(0, int((time.monotonic() - born) * 1000))
        response = json_exchange(configuration["controlEndpoint"], "/internal/agent/v1/metrics/batches",
            {**configuration["identity"], "samples": [sample]},
            {"X-Lisops-Agent-Service-Token": configuration["agentServiceToken"]})
        points = response.get("points", [])
        if len(points) != 1 or points[0].get("sampleId") != sample["sampleId"]:
            raise FixtureError("REPLAY_ACK_INVALID")
        if points[0].get("status") == "STORED":
            return
        if points[0].get("status") != "RETRY" or time.monotonic() >= deadline:
            raise FixtureError("REPLAY_POINT_NOT_CONFIRMED")
        time.sleep(0.2)


def restart_control(configuration: dict) -> None:
    """只重启明确加隔离标签的控制面，保持 PG、VM 和规则状态。

    Args:
        configuration: 含 controlContainer 的外部隔离配置。
    Raises:
        FixtureError: 容器无标签或 Docker 重启失败。
        OSError: Docker 无法执行。
    """
    container = configuration.get("controlContainer", "")
    docker_fixture(container)
    completed = subprocess.run(["docker", "restart", container], capture_output=True, check=False)
    if completed.returncode:
        raise FixtureError("REPLAY_CONTROL_RESTART_FAILED")
    api = BrowserApi(configuration)
    deadline = time.monotonic() + 30
    while True:
        try:
            api.request("/api/v1/metrics/catalog")
            return
        except FixtureError:
            if time.monotonic() >= deadline:
                raise FixtureError("REPLAY_RESTART_GAP_BUDGET")
            time.sleep(1)


def sampled_points(configuration: dict, scenario: dict) -> list[dict]:
    """使用真实采样时刻上传，间隔和重启均不会靠虚拟时钟压缩。

    Args:
        configuration: 独占当前连接及服务配置。
        scenario: 冻结的场景和预期。
    Returns:
        所有实际采样及回执完成时刻。
    Raises:
        FixtureError: 点无法确认或重启未恢复。
    """
    points = []
    for index, numeric in enumerate(scenario["values"]):
        if index:
            time.sleep(max(0, points[-1]["born"] + 15 - time.monotonic()))
        if scenario.get("gapBefore") == index:
            time.sleep(75)
        if scenario.get("restartBefore") == index:
            restart_control(configuration)
        born = time.monotonic()
        sample = {"sampleId": str(uuid.uuid4()), "metric": METRIC, "dimensions": {}, "collectedAt": int(time.time() * 1000),
                  "value": numeric, "sampleAgeMs": 0, "availability": "AVAILABLE", "reason": None}
        upload(configuration, sample, born)
        if scenario.get("duplicate"):
            upload(configuration, {**sample, "sampleId": str(uuid.uuid4())}, born)
        points.append({"sample": sample, "born": born, "confirmedAt": int(time.time() * 1000)})
    return points


def events_for_rule(api: BrowserApi, identity: dict, rule_id: str) -> list[dict]:
    """读取平台实际事件并过滤本回放规则，不把其他测试告警混入分母。

    Args:
        api: 当前公开 API 会话。
        identity: 明确目标主机。
        rule_id: 本次实际创建规则。
    Returns:
        附带真实证据与事件 ID 的告警。
    Raises:
        FixtureError: 告警或证据无法读取。
    """
    path = "/api/v1/alerts?" + urllib.parse.urlencode({"hostId": identity["hostId"], "page": 1, "size": 100})
    page = api.request(path)
    if page["total"] > 100:
        raise FixtureError("REPLAY_ALERT_PAGE_LIMIT")
    alerts = [alert for alert in page["items"] if alert["ruleId"] == rule_id]
    for alert in alerts:
        alert["evidence"] = api.request(f"/api/v1/alerts/{alert['id']}/evidence")
    return alerts


def assert_events(alerts: list[dict], expected: dict, points: list[dict]) -> None:
    """核对事件数量、状态、来源和唯一 ID，任何缺口都明确失败。

    Args:
        alerts: 实际平台告警及证据。
        expected: 固定场景预期。
        points: 实际采样清单，用于检查持续窗口时长。
    Raises:
        FixtureError: 数量、状态、来源或事件不一致。
    """
    for kind, count in [("THRESHOLD", expected["thresholdAlerts"]), ("NO_DATA", expected["noDataAlerts"])]:
        if len([alert for alert in alerts if alert["kind"] == kind]) != count:
            raise FixtureError("REPLAY_ALERT_COUNT_MISMATCH")
    event_ids = []
    for alert in alerts:
        detail = alert["evidence"]
        if alert["status"] != "RESOLVED" or detail["source"] != "VICTORIAMETRICS_CONFIRMED":
            raise FixtureError("REPLAY_ALERT_STATE_OR_SOURCE_MISMATCH")
        events = detail["events"]
        if sorted(event["eventType"] for event in events) != ["RECOVERED", "TRIGGERED"]:
            raise FixtureError("REPLAY_EVENT_TYPE_MISMATCH")
        event_ids.extend(event["eventId"] for event in events)
        if alert["kind"] == "THRESHOLD":
            first_high = next(point["sample"]["collectedAt"] for point in points if point["sample"]["value"] > 80)
            first_low = next(point["sample"]["collectedAt"] for point in points if point["sample"]["value"] < 70 and point["sample"]["collectedAt"] > first_high)
            if datetime.fromisoformat(alert["startedAt"].replace("Z", "+00:00")).timestamp() * 1000 < first_high + 180000:
                raise FixtureError("REPLAY_TRIGGER_DURATION_MISMATCH")
            if datetime.fromisoformat(alert["resolvedAt"].replace("Z", "+00:00")).timestamp() * 1000 < first_low + 120000:
                raise FixtureError("REPLAY_RECOVERY_DURATION_MISMATCH")
    if len(set(event_ids)) != len(event_ids):
        raise FixtureError("REPLAY_EVENT_ID_DUPLICATE")


def assert_query(api: BrowserApi, identity: dict, points: list[dict]) -> None:
    """重读实际 Java 图表，逐点比对值、毫秒和逻辑去重数量。

    Args:
        api: 当前受权查询会话。
        identity: 明确 fixture 主机/探针。
        points: 实际已确认输入清单。
    Raises:
        FixtureError: 点缺失、数值错误或物理重试重复计数。
    """
    response = api.request(f"/api/v1/hosts/{identity['hostId']}/metrics/query", {"agentId": identity["agentId"],
        "series": [{"metric": METRIC, "dimensions": {}}], "from": iso(points[0]["sample"]["collectedAt"]),
        "to": iso(int(time.time() * 1000) + 1), "stepSeconds": 15, "aggregation": "RAW"}, "POST")
    actual = response["series"][0]["points"]
    expected = {point["sample"]["collectedAt"]: point["sample"]["value"] for point in points}
    if {point["collectedAt"]: point["value"] for point in actual} != expected or any(point["logicalPoints"] != 1 for point in actual):
        raise FixtureError("REPLAY_QUERY_MISMATCH")


def replay(configuration: dict, case: str) -> dict:
    """执行一个真实时钟场景并冻结结果，结束后禁用本工具创建的规则。

    Args:
        configuration: 外部独占隔离配置。
        case: 固定回放场景。
    Returns:
        真实持续时间、逐点清单及平台事件。
    Raises:
        FixtureError: 上传、查询、原点或预期事件不符合合同。
    """
    for field in ("hostId", "agentId"):
        if not valid_entity_id(configuration["identity"][field]):
            raise FixtureError("FIXTURE_ENTITY_ID_INVALID")
    api = BrowserApi(configuration)
    rule = create_rule(api, configuration["identity"], case)
    started = time.monotonic()
    try:
        points = sampled_points(configuration, SCENARIOS[case])
        time.sleep(8)
        assert_query(api, configuration["identity"], points)
        alerts = events_for_rule(api, configuration["identity"], rule["id"])
        assert_events(alerts, SCENARIOS[case], points)
        latest = points[-1]["sample"]
        labels = json.dumps({"__name__": METRIC, "agent_id": configuration["identity"]["agentId"],
                             "host_id": configuration["identity"]["hostId"]}, sort_keys=True, separators=(",", ":"))
        origins = read_originals(configuration["victoriametrics"]["endpoint"], [{"canonicalLabels": labels, **latest}])
        if origins.get(digest(f"{labels}\n{latest['collectedAt']}")) != latest["value"]:
            raise FixtureError("REPLAY_VM_ORIGIN_MISSING")
        return {"case": case, "status": "COMPLETED", "ruleId": rule["id"], "elapsedSeconds": time.monotonic() - started,
                "realClock": True, "points": [{key: numeric for key, numeric in point.items() if key != "born"} for point in points], "alerts": alerts}
    finally:
        api.request(f"/api/v1/alert-rules/{rule['id']}", {**rule["configuration"], "enabled": False}, "PUT")


def main() -> int:
    """缺配置明确未运行；每个长时场景必须真实执行后才能写完成报告。

    Returns:
        完成为零、明确未配置为二、任何实际失败为一。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path)
    parser.add_argument("--case", choices=[*SCENARIOS, "all"], default="all")
    parser.add_argument("--output", type=Path, required=True)
    arguments = parser.parse_args()
    if not arguments.config:
        print(json.dumps({"status": "PLANNED", "reason": "ISOLATED_CONFIG_REQUIRED"}))
        return 2
    try:
        configuration = isolated_config(arguments.config)
        fixture_endpoint(configuration["controlContainer"], configuration["controlEndpoint"], configuration.get("controlContainerPort", 8080))
        fixture_endpoint(configuration["browserContainer"], configuration["browserEndpoint"], configuration.get("browserContainerPort", 8080))
        fixture_endpoint(configuration["victoriametrics"]["container"], configuration["victoriametrics"]["endpoint"], 8428)
        reports = [replay(configuration, case) for case in (SCENARIOS if arguments.case == "all" else [arguments.case])]
        arguments.output.mkdir(parents=True, exist_ok=False)
        (arguments.output / "replay-result.json").write_text(json.dumps(reports, indent=2) + "\n", encoding="utf-8")
    except (FixtureError, OSError, ValueError, KeyError) as failure:
        print(json.dumps({"status": "FAILED", "reason": str(failure) if isinstance(failure, FixtureError) else "REPLAY_FAILED"}))
        return 1
    print(json.dumps({"status": "COMPLETED", "cases": len(reports), "realClock": True}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
