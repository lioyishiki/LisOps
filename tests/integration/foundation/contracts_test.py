"""基础合同回归测试入口：用合成响应验证正常合同和结构漂移的拒绝行为。"""
import copy
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts"))

from contracts_openapi import ContractError, SPEC, check_document, validate_response


class OpenApiContractTests(unittest.TestCase):
    """覆盖基础 API 合同、共享错误信封及健康状态一致性。"""

    def setUp(self):
        """为每个用例重新加载合同并构造独立的合成身份响应。"""
        self.document = json.loads(SPEC.read_text(encoding="utf-8"))
        self.identity = {
            "code": "OK", "message": "成功",
            "data": {"role": "control-plane", "instanceId": "synthetic-instance", "version": "0.1.0-SNAPSHOT"},
            "requestId": "synthetic-contract-request", "traceId": "0123456789abcdef0123456789abcdef",
        }

    def test_implemented_document_is_valid(self):
        """确认当前合同及正常身份响应均可通过验证。"""
        check_document(self.document)
        validate_response(self.document, "/api/v1/identity", 200, self.identity)

    def test_duplicate_operation_id_is_rejected(self):
        """确认重复操作标识会被拒绝。"""
        self.document["paths"]["/livez"]["get"]["operationId"] = "getServiceIdentity"
        with self.assertRaisesRegex(ContractError, "unique"):
            check_document(self.document)

    def test_response_shape_drift_is_rejected(self):
        """确认响应缺少链路标识时校验失败。"""
        del self.identity["traceId"]
        with self.assertRaisesRegex(ContractError, "^response: response violates schema$"):
            validate_response(self.document, "/api/v1/identity", 200, self.identity)

    def test_missing_shared_error_model_is_rejected(self):
        """确认操作未声明共享错误响应时校验失败。"""
        del self.document["paths"]["/livez"]["get"]["responses"]["default"]
        with self.assertRaisesRegex(ContractError, "shared error"):
            check_document(self.document)

    def test_unknown_response_field_is_rejected(self):
        """确认合同外字段无法进入响应。"""
        self.identity["data"]["connectionString"] = "synthetic-not-a-connection"
        with self.assertRaisesRegex(ContractError, "^response: response violates schema$"):
            validate_response(self.document, "/api/v1/identity", 200, self.identity)

    def test_invalid_role_is_rejected(self):
        """确认未定义的服务角色被枚举约束拒绝。"""
        self.identity["data"]["role"] = "invented-role"
        with self.assertRaisesRegex(ContractError, "^response: response violates schema$"):
            validate_response(self.document, "/api/v1/identity", 200, self.identity)

    def test_not_ready_response_contract(self):
        """确认依赖未就绪响应符合 503 合同。"""
        response = copy.deepcopy(self.identity)
        response.update(code="DEPENDENCY_UNAVAILABLE", message="依赖尚未就绪", data={"status": "DOWN"})
        validate_response(self.document, "/readyz", 503, response)

    def test_health_http_status_cannot_disagree_with_payload(self):
        """确认 HTTP 成功状态不能搭配故障健康负载。"""
        response = copy.deepcopy(self.identity)
        response["data"] = {"status": "DOWN"}
        with self.assertRaisesRegex(ContractError, "contradicts"):
            validate_response(self.document, "/readyz", 200, response)


if __name__ == "__main__":
    unittest.main()
