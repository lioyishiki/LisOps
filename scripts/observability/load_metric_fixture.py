"""把外部已登记身份的合成历史流装载到专属隔离 PG/VM，逐批原点读回后才写确认元数据。"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import math
import re
import subprocess
import time
import urllib.parse
import uuid
from datetime import datetime, timezone
from pathlib import Path

from fixture_support import HISTORY_VERSION, FixtureError, digest, docker_fixture, document, exchange, fixture_endpoint, isolated_config, valid_entity_id


def postgres(configuration: dict, sql: str) -> str:
    """通过已加专属标签的容器本地 socket 装载无值元数据，不接受密码命令参数。

    Args:
        configuration: 外部隔离 PG 配置。
        sql: 由工具固定 SQL 和已验证字段构造的批次。
    Returns:
        实际 PostgreSQL 标准输出。
    Raises:
        FixtureError: 标识无效或 PostgreSQL 拒绝。
        OSError: Docker 无法执行。
    """
    database = configuration["postgres"]
    for field in ("user", "database"):
        if not re.fullmatch(r"[a-zA-Z0-9_]{1,63}", database[field]):
            raise FixtureError("FIXTURE_DATABASE_IDENTIFIER_INVALID")
    completed = subprocess.run(["docker", "exec", "-i", database["container"], "psql", "-X", "-q", "-t", "-A",
                                "-v", "ON_ERROR_STOP=1", "-U", database["user"], "-d", database["database"]],
                               input=sql, capture_output=True, text=True, encoding="utf-8", check=False)
    if completed.returncode:
        raise FixtureError("FIXTURE_POSTGRES_REJECTED")
    return completed.stdout.strip()


def validate_environment(configuration: dict, manifest: dict) -> str:
    """要求随机专用 schema、专属容器及已登记外部身份；拒绝生产和共享库。

    Args:
        configuration: 外部专用容器、库及回环端口。
        manifest: 已生成历史流的清单。
    Returns:
        已验证的随机独立 schema。
    Raises:
        FixtureError: 隔离边界、版本、身份、时刻或空库要求不满足。
        OSError: Docker 无法执行。
    """
    schema = configuration["postgres"]["schema"]
    if not re.fullmatch(r"lisops_observability_fixture_[a-f0-9]{32}", schema):
        raise FixtureError("FIXTURE_SCHEMA_REQUIRED")
    docker_fixture(configuration["postgres"]["container"])
    fixture_endpoint(configuration["victoriametrics"]["container"], configuration["victoriametrics"]["endpoint"], 8428)
    if not manifest.get("externalRegisteredIdentities") or manifest.get("version") != HISTORY_VERSION:
        raise FixtureError("REGISTERED_IDENTITY_STREAM_REQUIRED")
    if manifest["logicalAnchorMillis"] > int(time.time() * 1000) or manifest["logicalAnchorMillis"] < int(time.time() * 1000) - 43200000:
        raise FixtureError("FIXTURE_ANCHOR_OUTSIDE_ISOLATED_WINDOW")
    if postgres(configuration, f"SET search_path={schema}; SELECT count(*) FROM metric_point_keys;") != "0":
        raise FixtureError("EMPTY_FIXTURE_SCHEMA_REQUIRED")
    return schema


def validate_point(point: dict, catalogue: dict) -> None:
    """重算完整身份及摘要，历史接收字段必须符合生产质量和期限公式。

    Args:
        point: 离线流中的单个点。
        catalogue: 固定二十系列定义。
    Raises:
        FixtureError: 身份、数值、时间或摘要不一致。
        ValueError: UUID 编码无效。
        KeyError: 必填字段缺失。
    """
    for field in ("hostId", "agentId"):
        if not valid_entity_id(point[field]):
            raise FixtureError("FIXTURE_ENTITY_ID_INVALID")
    if str(uuid.UUID(point["sampleId"])) != point["sampleId"]:
        raise FixtureError("FIXTURE_UUID_INVALID")
    if type(point["collectedAt"]) is not int or not 1 <= point["collectedAt"] <= 9007199254740991:
        raise FixtureError("FIXTURE_TIMESTAMP_INVALID")
    series = catalogue.get(point["metric"])
    if series is None or point["dimensions"] != series["dimensions"] or point["unit"] != series["unit"]:
        raise FixtureError("FIXTURE_SERIES_MISMATCH")
    labels = json.dumps({"__name__": point["metric"], "host_id": point["hostId"], "agent_id": point["agentId"],
                         **point["dimensions"]}, sort_keys=True, separators=(",", ":"))
    numeric = point["value"]
    if type(numeric) is not int or numeric < 0 or series["unit"] == "percent" and numeric > 100:
        raise FixtureError("FIXTURE_NUMERIC_INVALID")
    if point["canonicalLabels"] != labels or point["seriesKey"] != digest(labels) or point["pointKey"] != digest(f"{labels}\n{point['collectedAt']}"):
        raise FixtureError("FIXTURE_IDENTITY_MISMATCH")
    if point["contentHash"] != digest(f"{labels}\n{point['collectedAt']}\n{numeric}\n{series['unit']}\nv1"):
        raise FixtureError("FIXTURE_CONTENT_HASH_MISMATCH")
    if point["sampleId"] != str(uuid.UUID(bytes=bytes.fromhex(point["pointKey"][:32]), version=4)):
        raise FixtureError("FIXTURE_SAMPLE_ID_MISMATCH")
    if point["firstReceivedAt"] != point["collectedAt"] + 100 or point["firstConfirmedAt"] != point["collectedAt"] + 200:
        raise FixtureError("FIXTURE_SYNTHETIC_TIMING_INVALID")


def import_body(points: list[dict]) -> bytes:
    """只把原始数值写到 VM Prometheus 导入正文。

    Args:
        points: 完整验证后的固定点批次。
    Returns:
        VM 支持的 Prometheus 明文导入字节。
    """
    lines = []
    for point in points:
        labels = json.loads(point["canonicalLabels"])
        dimensions = ",".join(f'{key}="{numeric}"' for key, numeric in sorted(labels.items()) if key != "__name__")
        lines.append(f"{point['metric']}{{{dimensions}}} {point['value']} {point['collectedAt']}\n")
    return "".join(lines).encode()


def read_originals(endpoint: str, points: list[dict]) -> dict:
    """在原始导出中核对实际标签、毫秒和值，物理重复只能同值。

    Args:
        endpoint: 明确回环 VM 地址。
        points: 不超过二十条系列的已验证点批次。
    Returns:
        实际物理导出按规范点键去重后的数值映射。
    Raises:
        FixtureError: 导出不可用、身份不符、物理异值或记录超限。
        ValueError: VM 响应不是合法 JSON。
        KeyError: VM 导出缺少必要字段。
    """
    selectors = sorted({point["canonicalLabels"] for point in points})
    if not selectors or len(selectors) > 20:
        raise FixtureError("FIXTURE_VM_SERIES_LIMIT")
    parameters = [("reduce_mem_usage", "1"), ("max_rows_per_line", "1000"),
                  ("start", str(min(point["collectedAt"] for point in points) / 1000)),
                  ("end", str(max(point["collectedAt"] for point in points) / 1000))]
    for labels in selectors:
        parameters.append(("match[]", "{" + ",".join(f'{key}="{numeric}"' for key, numeric in sorted(json.loads(labels).items())) + "}"))
    originals = {}
    physical_count = 0
    for line in exchange(endpoint, "/api/v1/export?" + urllib.parse.urlencode(parameters)).splitlines():
        exported = json.loads(line)
        labels = json.dumps(exported["metric"], sort_keys=True, separators=(",", ":"))
        if labels not in selectors or len(exported["values"]) != len(exported["timestamps"]):
            raise FixtureError("FIXTURE_VM_EXPORT_INVALID")
        physical_count += len(exported["values"])
        if physical_count > 100000:
            raise FixtureError("FIXTURE_VM_RECORD_LIMIT")
        for timestamp, numeric in zip(exported["timestamps"], exported["values"]):
            if type(timestamp) is not int or type(numeric) not in (int, float) or not math.isfinite(numeric):
                raise FixtureError("FIXTURE_VM_EXPORT_INVALID")
            key = digest(f"{labels}\n{timestamp}")
            if key in originals and originals[key] != numeric:
                raise FixtureError("FIXTURE_VM_PHYSICAL_CONFLICT")
            originals[key] = numeric
            if len(originals) > 100000:
                raise FixtureError("FIXTURE_VM_RECORD_LIMIT")
    return originals


def confirm_vm(endpoint: str, points: list[dict]) -> None:
    """真实导入后只读等待可见性，缺失或异值时不写 PG CONFIRMED。

    Args:
        endpoint: 明确回环 VM 地址。
        points: 当前独立导入批次。
    Raises:
        FixtureError: 请求失败、原点异值或二十秒内不可见。
        ValueError: VM 响应无法解析。
        KeyError: VM 响应缺少必要字段。
    """
    exchange(endpoint, "/api/v1/import/prometheus", import_body(points), {"Content-Type": "text/plain"})
    expected = {point["pointKey"]: point["value"] for point in points}
    deadline = time.monotonic() + 20
    while True:
        observed = read_originals(endpoint, points)
        if any(key in observed and observed[key] != numeric for key, numeric in expected.items()):
            raise FixtureError("FIXTURE_VM_CONTENT_CONFLICT")
        if all(key in observed for key in expected):
            return
        if time.monotonic() >= deadline:
            raise FixtureError("FIXTURE_VM_NOT_CONFIRMED")
        time.sleep(0.2)


def instant(timestamp: int) -> str:
    """把合成整数毫秒编码为 PG 明确 UTC 时间，不使用数据库实际接收时间冒充。

    Args:
        timestamp: 合成逻辑时刻毫秒。
    Returns:
        带 UTC 时区的毫秒时间文本。
    """
    return datetime.fromtimestamp(timestamp / 1000, timezone.utc).isoformat(timespec="milliseconds")


def copy_rows(table: str, columns: str, rows: list[list]) -> str:
    """只编码工具自己构造的无制表符字段，不接受任意表名或 SQL 输入。

    Args:
        table: 工具源码中的固定表名。
        columns: 工具源码中的固定列集合。
        rows: 只含已验证无值身份及时间字段的行。
    Returns:
        psql 标准输入支持的 COPY 段。
    """
    return f"COPY {table}({columns}) FROM STDIN;\n" + "\n".join("\t".join(map(str, row)) for row in rows) + "\n\\.\n"


def persist_batch(configuration: dict, schema: str, points: list[dict]) -> None:
    """原点核验后在短事务装载无值确认账；既有身份或错误归属使整批回滚。

    Args:
        configuration: 当前隔离库及恢复代际。
        schema: 已验证专用 schema。
        points: 已经由 VM 精确原点核验的批次。
    Raises:
        FixtureError: 恢复代际、身份绑定、登记或 PG 提交失败。
        OSError: Docker 无法执行。
    """
    generation = configuration["recoveryGeneration"]
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", generation):
        raise FixtureError("FIXTURE_GENERATION_INVALID")
    statements = [f"BEGIN; SET LOCAL search_path={schema}; SET LOCAL lock_timeout='100ms'; SELECT pg_advisory_xact_lock(1280267085);"]
    for point in {point["seriesKey"]: point for point in points}.values():
        statements.append(series_statement(point, generation))
    keys = [[point[field] for field in ("pointKey", "seriesKey", "canonicalLabels", "collectedAt", "contentHash", "hostId", "agentId")]
            + [generation, 1, instant(point["firstReceivedAt"])] for point in points]
    statements.append(copy_rows("metric_point_keys", "point_key,series_key,canonical_labels,collected_at,content_hash,host_id,agent_id,recovery_generation,credential_version,first_received_at", keys))
    receipts = [[point["pointKey"], instant(point["firstReceivedAt"]), 100, "{GOOD}", "CONFIRMED", "FIXTURE_CONFIRMED", "MATCH",
                 instant(point["firstReceivedAt"] + 600000), instant(point["firstReceivedAt"] + 900000),
                 instant(point["firstReceivedAt"] + 605400000), instant(point["firstConfirmedAt"]),
                 instant(point["firstConfirmedAt"]), instant(point["firstReceivedAt"])] for point in points]
    statements.append(copy_rows("metric_receipts", "point_key,first_received_at,first_sample_age_ms,quality,status,reason,storage_outcome,retry_until,hard_deadline,protect_until,first_confirmed_at,terminal_at,next_check_at", receipts))
    statements.append(copy_rows("metric_sample_associations", "agent_id,sample_id,point_key", [[point["agentId"], point["sampleId"], point["pointKey"]] for point in points]))
    statements.append("COMMIT;")
    postgres(configuration, "\n".join(statements))


def series_statement(point: dict, generation: str) -> str:
    """只对真实绑定且 root/aggregate 已显式登记的 fixture 身份预留系列。

    Args:
        point: 已完整核对身份及内容摘要的点。
        generation: 明确当前恢复代际。
    Returns:
        固定身份检查及有限系列预留 SQL。
    """
    host, agent = point["hostId"], point["agentId"]
    registration = ""
    for dimension, alias in point["dimensions"].items():
        registration += f" AND EXISTS(SELECT 1 FROM metric_dimension_registrations WHERE agent_id='{agent}' AND dimension='{dimension}' AND alias='{alias}')"
    return f"""DO $$ BEGIN IF NOT EXISTS(SELECT 1 FROM agents WHERE id='{agent}' AND host_id='{host}'
        AND credential_version=1 AND recovery_generation='{generation}' AND revoked_at IS NULL {registration})
        THEN RAISE EXCEPTION 'FIXTURE_BINDING_OR_REGISTRATION_REQUIRED'; END IF;
        IF NOT EXISTS(SELECT 1 FROM metric_series_registry WHERE series_key='{point['seriesKey']}')
        AND ((SELECT count(*) FROM metric_series_registry WHERE agent_id='{agent}')>=200
        OR (SELECT count(*) FROM metric_series_registry)>=2200) THEN RAISE EXCEPTION 'FIXTURE_SERIES_BUDGET'; END IF; END $$;
        INSERT INTO metric_series_registry(series_key,canonical_labels,host_id,agent_id,metric,retain_until)
        VALUES ('{point['seriesKey']}','{point['canonicalLabels']}','{host}','{agent}','{point['metric']}',clock_timestamp()+interval '7 days 10 minutes')
        ON CONFLICT(series_key) DO UPDATE SET retain_until=greatest(metric_series_registry.retain_until,excluded.retain_until);"""


def load(arguments: argparse.Namespace) -> dict:
    """逐批核验并装载隔离历史，记录真实装载耗时，保留容量与稳态为未运行状态。

    Args:
        arguments: 外部配置及离线流目录。
    Returns:
        实际装载数量及耗时，长期稳态和故障仍为未运行。
    Raises:
        FixtureError: 文件完整性、隔离环境、VM 或 PG 核验失败。
        OSError: 文件或 Docker 不可用。
        ValueError: 历史流不是合法 JSON。
        KeyError: 配置或流缺少必要字段。
    """
    configuration = isolated_config(arguments.config)
    manifest = document(arguments.fixture / "manifest.json")
    with (arguments.fixture / "history.ndjson.gz").open("rb") as compressed:
        if hashlib.file_digest(compressed, "sha256").hexdigest() != manifest["streamSha256"]:
            raise FixtureError("FIXTURE_STREAM_HASH_MISMATCH")
    schema = validate_environment(configuration, manifest)
    catalogue = {series["metric"]: series for series in document(Path(__file__).with_name("capacity-series.json"))["series"]}
    began = time.monotonic()
    count = 0
    batch = []
    with gzip.open(arguments.fixture / "history.ndjson.gz", "rt", encoding="utf-8") as stream:
        for line in stream:
            point = json.loads(line)
            validate_point(point, catalogue)
            if batch and point["agentId"] != batch[0]["agentId"]:
                confirm_vm(configuration["victoriametrics"]["endpoint"], batch)
                persist_batch(configuration, schema, batch)
                count += len(batch)
                batch.clear()
            batch.append(point)
            if len(batch) == 1000:
                confirm_vm(configuration["victoriametrics"]["endpoint"], batch)
                persist_batch(configuration, schema, batch)
                count += len(batch)
                batch.clear()
        if batch:
            confirm_vm(configuration["victoriametrics"]["endpoint"], batch)
            persist_batch(configuration, schema, batch)
            count += len(batch)
    if count != manifest["totalPoints"]:
        raise FixtureError("FIXTURE_COUNT_MISMATCH")
    return {"status": "LOADED", "syntheticHistory": True, "points": count,
            "elapsedSeconds": time.monotonic() - began, "steadyStateStatus": "PLANNED", "faultWindowStatus": "PLANNED"}


def main() -> int:
    """缺隔离配置时明确未运行并非零退出，避免把文件生成当成真实容量结果。

    Returns:
        完成为零、未配置为二、实际失败为一。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fixture", type=Path, required=True)
    parser.add_argument("--config", type=Path)
    arguments = parser.parse_args()
    if not arguments.config:
        print(json.dumps({"status": "PLANNED", "reason": "ISOLATED_CONFIG_REQUIRED"}))
        return 2
    try:
        report = load(arguments)
    except (FixtureError, OSError, ValueError, KeyError) as failure:
        print(json.dumps({"status": "FAILED", "reason": str(failure) if isinstance(failure, FixtureError) else "FIXTURE_LOAD_FAILED"}))
        return 1
    (arguments.fixture / "load-result.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
