"""验证实体十进制精度边界与随机样本身份职责互不混淆。"""
from __future__ import annotations

import argparse
import json
import tempfile
import unittest
from pathlib import Path

from fixture_support import FixtureError, document, valid_entity_id
from load_metric_fixture import validate_point
from metric_fixture import HistoricalTiming, identity_list, observation


class FixtureIdentityTest(unittest.TestCase):
    """确保生成器和装载器共享同一实体身份边界。"""

    def test_positive_int64_text_preserves_precision(self):
        """接受精度边界两侧及最大正 int64，拒绝数值、别名、UUID 与溢出。"""
        for candidate in ("1", "9007199254740991", "9007199254740993", "9223372036854775807"):
            self.assertTrue(valid_entity_id(candidate), candidate)
        for candidate in (None, 1, True, "", "0", "-1", "+1", "01", "1.0", "1e3", "1\n", " 1", "１",
                          "9223372036854775808", "00000000-0000-4000-8000-000000000001"):
            self.assertFalse(valid_entity_id(candidate), repr(candidate))

    def test_external_registered_ids_require_decimal_strings(self):
        """外部身份从文件读出后保持精确原文，旧 UUID 不能流入装载链路。"""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "identities.json"
            arguments = argparse.Namespace(identities=path, agents=1, seed="boundary")
            expected = [{"hostId": "9007199254740993", "agentId": "9223372036854775807"}]
            path.write_text(json.dumps({"identities": expected}), encoding="utf-8")
            self.assertEqual(identity_list(arguments), expected)
            expected[0]["hostId"] = "00000000-0000-4000-8000-000000000001"
            path.write_text(json.dumps({"identities": expected}), encoding="utf-8")
            with self.assertRaisesRegex(FixtureError, "FIXTURE_IDENTITY_INVALID"):
                identity_list(arguments)

    def test_offline_ids_are_decimal_deterministic_and_unique(self):
        """离线占位身份只供文件复算，仍覆盖一百个探针的唯一身份。"""
        arguments = argparse.Namespace(identities=None, agents=100, seed="fixed-boundary")
        identities = identity_list(arguments)
        self.assertEqual(identities, identity_list(arguments))
        self.assertEqual(len({identity[field] for identity in identities for field in ("hostId", "agentId")}), 200)
        self.assertTrue(all(valid_entity_id(identity[field]) for identity in identities for field in ("hostId", "agentId")))

    def test_metric_hashes_use_decimal_entities_and_uuid_samples(self):
        """真实重算点身份与摘要，保留 UUID 样本而拒绝把样本或实体职责互换。"""
        series = document(Path(__file__).with_name("capacity-series.json"))["series"][0]
        point = observation({"hostId": "9007199254740993", "agentId": "9223372036854775807"},
                            series, HistoricalTiming(1700000000000, 1, "RAW_WINDOW"))
        catalogue = {series["metric"]: series}
        validate_point(point, catalogue)
        for invalid in ("0", "01", "9223372036854775808", "00000000-0000-4000-8000-000000000001"):
            with self.assertRaisesRegex(FixtureError, "FIXTURE_ENTITY_ID_INVALID"):
                validate_point({**point, "hostId": invalid}, catalogue)
        with self.assertRaises(ValueError):
            validate_point({**point, "sampleId": "9007199254740993"}, catalogue)


if __name__ == "__main__":
    unittest.main()
