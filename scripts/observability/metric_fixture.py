"""生成可复算的固定二十系列历史流；真实上传和长期容量结果由独立运行另行产生。"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path

from fixture_support import FixtureError, digest, document

VERSION = "lisops-host-history-v1"
NAMESPACE = uuid.UUID("fbf208d1-44ea-4e2d-85be-08d46b5fda07")


@dataclass(frozen=True)
class HistoricalTiming:
    """绑定一个合成点的逻辑时刻、生成轮次和边界群组。"""

    collected_at: int
    round_index: int
    cohort: str


def identity_list(arguments: argparse.Namespace) -> list[dict]:
    """优先使用外部已登记身份；未给出时仅生成无线上权限的确定性离线身份。

    Args:
        arguments: 身份文件、固定种子及探针数量。
    Returns:
        恰好指定数量的不重复标准 UUID 身份。
    Raises:
        FixtureError: 身份数量或编码不满足约束。
        ValueError: 外部 UUID 非法。
        KeyError: 身份文档缺少必要字段。
    """
    if arguments.identities:
        identities = document(arguments.identities)["identities"]
    else:
        identities = [{"hostId": str(uuid.uuid5(NAMESPACE, f"{arguments.seed}:host:{index}")),
                       "agentId": str(uuid.uuid5(NAMESPACE, f"{arguments.seed}:agent:{index}"))}
                      for index in range(arguments.agents)]
    if len(identities) != arguments.agents:
        raise FixtureError("FIXTURE_IDENTITY_COUNT_MISMATCH")
    for identity in identities:
        for field in ("hostId", "agentId"):
            if str(uuid.UUID(identity[field])) != identity[field]:
                raise FixtureError("FIXTURE_IDENTITY_INVALID")
    if len({identity["agentId"] for identity in identities}) != len(identities):
        raise FixtureError("FIXTURE_IDENTITY_DUPLICATE")
    return identities


def measurement(metric: str, round_index: int) -> int:
    """使用整数合成值，避免十进制规范化差异掩盖点摘要错误。

    Args:
        metric: 固定目录指标。
        round_index: 确定性非负生成轮次。
    Returns:
        合法范围内的合成整数。
    """
    if "percent" in metric:
        return 25 + round_index % 25
    if "logical_cores" in metric:
        return 4
    if "bytes" in metric:
        return 1048576 + round_index * 16
    return 1 + round_index


def observation(identity: dict, series: dict, timing: HistoricalTiming) -> dict:
    """创建明确标注合成接收字段的点；数值只进入离线流及 VM，不进入 PG 列。

    Args:
        identity: 固定主机和探针身份。
        series: 固定指标、维度和单位。
        timing: 绑定的逻辑时刻、轮次及边界群组。
    Returns:
        可被 loader 重算点身份和内容摘要的观测。
    """
    timestamp = timing.collected_at
    labels = json.dumps({"__name__": series["metric"], "host_id": identity["hostId"],
                         "agent_id": identity["agentId"], **series["dimensions"]}, sort_keys=True, separators=(",", ":"))
    point_key = digest(f"{labels}\n{timestamp}")
    numeric = measurement(series["metric"], timing.round_index)
    return {**identity, "metric": series["metric"], "dimensions": series["dimensions"], "unit": series["unit"],
            "canonicalLabels": labels, "seriesKey": digest(labels), "pointKey": point_key,
            "sampleId": str(uuid.UUID(bytes=bytes.fromhex(point_key[:32]), version=4)),
            "collectedAt": timestamp, "value": numeric,
            "contentHash": digest(f"{labels}\n{timestamp}\n{numeric}\n{series['unit']}\nv1"),
            "firstReceivedAt": timestamp + 100, "firstConfirmedAt": timestamp + 200,
            "sampleAgeMs": 100, "quality": ["GOOD"], "syntheticFields": ["firstReceivedAt", "firstConfirmedAt"],
            "cohort": timing.cohort}


def history(identities: list[dict], catalogue: list[dict], anchor: int, rounds: int):
    """产生半开原始窗口、额外十分钟保护边界及恰界三点，不缩短生产 TTL。

    Args:
        identities: 固定主机和探针清单。
        catalogue: 恰好二十条固定系列。
        anchor: 半开窗口逻辑终点毫秒。
        rounds: 原始窗口的十五秒轮次数。
    Yields:
        带合成来源标记的历史观测。
    """
    for identity in identities:
        for round_index in range(-40, rounds):
            timestamp = anchor - (rounds - round_index) * 15000
            cohort = "RAW_WINDOW" if round_index >= 0 else "PROTECTION_MARGIN"
            for series in catalogue:
                yield observation(identity, series, HistoricalTiming(timestamp, round_index + 40, cohort))
    # 接收时间加100ms，因此用相减100ms令 protectUntil 精确落到 anchor 附近。
    cutoff = anchor - 605400000 - 100
    for offset, cohort in [(-1, "BEFORE_PROTECTION"), (0, "AT_PROTECTION"), (1, "AFTER_PROTECTION")]:
        yield observation(identities[0], catalogue[0], HistoricalTiming(cutoff + offset, 1, cohort))


def generate(arguments: argparse.Namespace) -> dict:
    """流式写入独立新目录并记录哈希、实际耗时和原始分母，不宣称系统真实运行七天。

    Args:
        arguments: 已解析的种子、身份、规模、时刻和输出路径。
    Returns:
        带实际生成耗时及原始分母的 manifest。
    Raises:
        FixtureError: 目录或逻辑时刻无效。
        OSError: 输出已存在或不能写入。
        ValueError: 逻辑时间或身份编码无效。
        KeyError: 外部身份文档缺少字段。
    """
    identities = identity_list(arguments)
    catalogue = document(Path(__file__).with_name("capacity-series.json"))["series"]
    if len(catalogue) != 20 or len({row["metric"] for row in catalogue}) != 20:
        raise FixtureError("FIXED_TWENTY_SERIES_REQUIRED")
    anchor = datetime.fromisoformat(arguments.anchor.replace("Z", "+00:00"))
    if anchor.tzinfo is None:
        raise FixtureError("FIXTURE_ANCHOR_TIMEZONE_REQUIRED")
    timestamp = int(anchor.timestamp() * 1000)
    arguments.output.mkdir(parents=True, exist_ok=False)
    started = time.monotonic()
    with gzip.open(arguments.output / "history.ndjson.gz", "wt", encoding="utf-8", newline="\n") as stream:
        count = 0
        for point in history(identities, catalogue, timestamp, arguments.rounds):
            stream.write(json.dumps(point, separators=(",", ":"), allow_nan=False) + "\n")
            count += 1
    elapsed = time.monotonic() - started
    with (arguments.output / "history.ndjson.gz").open("rb") as compressed:
        stream_hash = hashlib.file_digest(compressed, "sha256").hexdigest()
    manifest = {"version": VERSION, "seed": arguments.seed, "anchor": anchor.isoformat(), "logicalAnchorMillis": timestamp,
                "executedAt": datetime.now(timezone.utc).isoformat(), "syntheticHistory": True,
                "externalRegisteredIdentities": arguments.identities is not None, "identities": identities,
                "seriesPerAgent": 20, "intervalSeconds": 15, "rounds": arguments.rounds,
                "rawWindowPoints": len(identities) * 20 * arguments.rounds,
                "protectionMarginPoints": len(identities) * 20 * 40, "boundaryCohortPoints": 3,
                "totalPoints": count, "elapsedSeconds": elapsed, "pointsPerSecond": count / max(elapsed, 0.001),
                "compressedBytes": (arguments.output / "history.ndjson.gz").stat().st_size,
                "streamSha256": stream_hash,
                "longRunningCapacityStatus": "PLANNED"}
    (arguments.output / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def main() -> int:
    """检查规模后显式生成历史文件；没有隐式连接数据库或写入平台的行为。

    Returns:
        文件已生成为零，任何生成失败为一。
    """
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--anchor", required=True, help="固定且带时区的逻辑基准时刻")
    parser.add_argument("--agents", type=int, default=11, help="1..100，扩展规模需要独立运行")
    parser.add_argument("--rounds", type=int, default=40320, help="1..40320，完整七天为40320轮")
    parser.add_argument("--seed", default=VERSION)
    parser.add_argument("--identities", type=Path, help="外部已登记身份 JSON；线上装载必须提供")
    arguments = parser.parse_args()
    if not 1 <= arguments.agents <= 100 or not 1 <= arguments.rounds <= 40320:
        parser.error("agents requires 1..100; rounds requires 1..40320")
    try:
        manifest = generate(arguments)
    except (FixtureError, OSError, ValueError, KeyError) as failure:
        print(json.dumps({"status": "FAILED", "reason": str(failure) if isinstance(failure, FixtureError) else "FIXTURE_GENERATION_FAILED"}))
        return 1
    print(json.dumps({"status": "GENERATED", "totalPoints": manifest["totalPoints"],
                      "capacityStatus": manifest["longRunningCapacityStatus"]}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
