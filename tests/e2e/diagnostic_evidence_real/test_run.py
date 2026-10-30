"""仅测试捕获器的离线断言边界，不用合成内容冒充真实平台证据。"""

import json
import tempfile
import unittest
from pathlib import Path

import run


class CaptureBoundaryTests(unittest.TestCase):
    """核对精确字节提取、失败状态、缺来源和越权 fixture 路径。"""

    def test_original_json_bytes_are_preserved(self):
        """浮点字面量与 Unicode 原字节必须保留，不能重序列化后校验哈希。"""
        raw = '{"code":"OK","message":"成功","data":{"value":1.00,"text":"中文"},"requestId":"x"}'.encode()
        value, encoded = run.data_bytes(raw)
        self.assertEqual(value["value"], 1)
        self.assertEqual(encoded, '{"value":1.00,"text":"中文"}'.encode())

    def test_failure_envelope_is_not_empty_success(self):
        """API 错误不能被解释为可用的空证据。"""
        with self.assertRaises(run.EvidenceFailure):
            run.data_bytes(b'{"code":"SOURCE_UNAVAILABLE","data":null}')

    def test_one_missing_source_rejects_manifest(self):
        """即使其他来源存在，缺少任一必需来源也必须失败。"""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "manifest.json"
            path.write_text(json.dumps({"sources": {"process": {}}}))
            with self.assertRaises(run.EvidenceFailure):
                run.verify({}, path)

    def test_fixture_path_cannot_escape_bundle(self):
        """四类来源齐全也不得跟随 manifest 的任意文件路径。"""
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "manifest.json"
            sources = {name: {"file": "../private.json"} for name in run.SOURCES}
            path.write_text(json.dumps({"sources": sources}))
            with self.assertRaises(run.EvidenceFailure):
                run.verify({}, path)


if __name__ == "__main__":
    unittest.main()
