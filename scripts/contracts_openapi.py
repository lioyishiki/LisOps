#!/usr/bin/env python3
"""基础 API 合同检查：校验已实现的 OpenAPI 子集和实际 JSON 响应结构。"""

import argparse
import json
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = ROOT / "contracts/openapi/foundation-v1.openapi.json"
HTTP_METHODS = {"get", "post", "put", "patch", "delete", "head", "options"}


class ContractError(ValueError):
    """表示合同结构或响应校验失败，供调用方区分合同错误。"""

    pass


def resolve(document: dict, schema: dict) -> dict:
    """解析本地组件引用，拒绝外部引用或找不到的组件。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。
        schema: 可能含本地 $ref 的 Schema 或响应定义。

    Returns:
        引用指向的本地定义；无引用时原样返回输入定义。

    Raises:
        ContractError: 引用不是本地组件，或引用路径中的组件不存在。
    """
    if "$ref" not in schema:
        return schema
    reference = schema["$ref"]
    if not reference.startswith("#/components/"):
        raise ContractError("Only local component references are supported")
    resolved = document
    for segment in reference[2:].split("/"):
        if segment not in resolved:
            raise ContractError(f"Unresolved component reference: {reference}")
        resolved = resolved[segment]
    return resolved


def operations(document: dict):
    """遍历路径中实际定义的 HTTP 操作，跳过非方法属性。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。

    Yields:
        每个已定义 HTTP 操作的路径、方法和操作字典三元组。
    """
    for path, path_definition in document["paths"].items():
        for method, operation in path_definition.items():
            if method in HTTP_METHODS:
                yield path, method, operation


def response_schema(document: dict, operation: dict, status: str) -> dict:
    """选择指定状态码或默认响应对应的 JSON Schema。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。
        operation: 具有 responses 映射的单个 HTTP 操作定义。
        status: 待选择的字符串 HTTP 状态码，未匹配时使用 default。

    Returns:
        对应响应的 application/json Schema 定义。

    Raises:
        ContractError: 选定响应含有不能解析的组件引用。
    """
    responses = operation["responses"]
    response = resolve(document, responses.get(status, responses["default"]))
    return response["content"]["application/json"]["schema"]


def check_document(document: dict) -> None:
    """验证 OpenAPI 版本、操作标识唯一性、共享错误模型和全部 Schema。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。

    Raises:
        ContractError: 版本、非空路径、操作唯一性、共享错误模型或 Schema 子集违反约束。
    """
    if document.get("openapi") != "3.1.0" or not document.get("paths"):
        raise ContractError("Expected a nonempty OpenAPI 3.1.0 document")
    operation_ids = set()
    for _, _, operation in operations(document):
        operation_id = operation.get("operationId")
        if not operation_id or operation_id in operation_ids:
            raise ContractError("Every operationId must be present and unique")
        operation_ids.add(operation_id)
        check_error_model(document, operation)
    for schema in document["components"]["schemas"].values():
        check_schema(document, schema)


def check_error_model(document: dict, operation: dict) -> None:
    """要求每个操作引用完整的共享错误响应信封。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。
        operation: 必须引用完整共享错误信封的 HTTP 操作定义。

    Raises:
        ContractError: 缺少 default 错误响应、错误响应未引用共享模型或信封必填项不完整。
    """
    if "default" not in operation.get("responses", {}):
        raise ContractError("Every operation requires the shared error response")
    expected = {"$ref": "#/components/schemas/ErrorResponse"}
    if response_schema(document, operation, "default") != expected:
        raise ContractError("Every operation must reference ErrorResponse")
    error = document["components"]["schemas"].get("ErrorResponse", {})
    required = {"code", "message", "data", "requestId", "traceId"}
    if set(error.get("required", [])) != required:
        raise ContractError("ErrorResponse must require the complete response envelope")


def check_schema(document: dict, schema: dict) -> None:
    """通过标准工具检查 Schema，并保留项目严格对象策略。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。
        schema: 需要递归检查的响应 Schema 定义。

    Raises:
        ContractError: 对象未拒绝未知字段，或必填字段没有对应定义。
        RuntimeError: 标准工具报告 Schema 无效或无法运行。
    """
    check_strict_objects(document, schema, set())
    run_standard_tool(["--validate"], {"document": document, "schema": schema, "checkSchema": True})


def check_strict_objects(document: dict, schema: dict, visited: set[int]) -> None:
    """保留项目响应对象的未知字段策略，通用 Schema 合法性仍由 Ajv 检查。

    Args:
        document: 提供本地组件引用的合同。
        schema: 当前待检查定义。
        visited: 已检查节点，避免递归引用形成循环。

    Raises:
        ContractError: 任意嵌套响应对象未拒绝未知字段。
    """
    schema = resolve(document, schema)
    if id(schema) in visited:
        return
    visited.add(id(schema))
    if schema.get("type") == "object":
        if schema.get("additionalProperties") is not False:
            raise ContractError("Response objects must reject unexpected fields")
        if not set(schema.get("required", [])).issubset(schema.get("properties", {})):
            raise ContractError("Required fields must have schema definitions")
    nested = list(schema.get("properties", {}).values())
    if isinstance(schema.get("items"), dict):
        nested.append(schema["items"])
    for keyword in ("oneOf", "anyOf", "allOf", "prefixItems"):
        nested.extend(schema.get(keyword, []))
    for child in nested:
        if isinstance(child, dict):
            check_strict_objects(document, child, visited)


def standard_openapi_types(spec: Path) -> str:
    """使用锁定的 openapi-typescript 生成类型，不再自行解释 Schema 类型。

    Args:
        spec: 已通过项目合同检查的 OpenAPI 文件。

    Returns:
        标准工具生成的完整 TypeScript 声明。

    Raises:
        RuntimeError: Node 不可用或标准生成器执行失败。
    """
    return run_standard_tool([str(spec)])


def run_standard_tool(arguments: list[str], command: dict | None = None) -> str:
    """调用前端锁定的标准工具，保持 Python 命令入口和错误退出语义。

    Args:
        arguments: 工具参数，不经 shell 拼接。
        command: 可选的标准校验输入，通过 stdin 传递。

    Returns:
        工具的标准输出。

    Raises:
        RuntimeError: Node 不可用或工具执行失败。
    """
    node = shutil.which("node")
    if node is None:
        raise RuntimeError("Node is required; install the locked lisops-web dependencies")
    completed = subprocess.run(
        [node, str(ROOT / "lisops-web/scripts/openapi-types.mjs"), *arguments],
        input=json.dumps(command) if command is not None else None,
        capture_output=True, text=True, encoding="utf-8", timeout=120,
    )
    if completed.returncode:
        raise RuntimeError("Standard OpenAPI tool failed: " + completed.stderr)
    return completed.stdout


def validate_instance(document: dict, schema: dict, payload, location: str = "response") -> None:
    """通过 Ajv 验证响应，通用约束与浏览器共用成熟实现。

    Args:
        document: 提供本地引用的 OpenAPI 合同。
        schema: 当前响应的 JSON Schema。
        payload: 待验证响应。
        location: 项目错误中的安全位置标识。

    Raises:
        ContractError: 响应不符合标准 Schema。
        RuntimeError: 标准校验工具不可用。
    """
    checked = json.loads(run_standard_tool(["--validate"], {"document": document, "schema": schema, "payload": payload}))
    if not checked["valid"]:
        raise ContractError(f"{location}: response violates schema")


def validate_response(document: dict, path: str, status: int, payload: dict) -> None:
    """验证指定 GET 响应，并检查健康状态与 HTTP 状态码的一致性。

    Args:
        document: 待校验的基础 OpenAPI 文档，包含本地组件定义与路径操作。
        path: 文档中已定义 GET 操作的 API 路径。
        status: 实际收到的 HTTP 整数状态码。
        payload: 实际响应解码后的 JSON 字典。

    Raises:
        ContractError: 响应结构无效，或健康负载与 HTTP 状态码、业务码相矛盾。
    """
    operation = document["paths"][path]["get"]
    validate_instance(document, response_schema(document, operation, str(status)), payload)
    if path in {"/livez", "/readyz"}:
        expected = {200: {"UP"} if path == "/livez" else {"UP", "DEGRADED"}, 503: {"DOWN"}}
        if status in expected and payload["data"]["status"] not in expected[status]:
            raise ContractError("Health status contradicts the HTTP response status")
        expected_code = {200: "OK", 503: "DEPENDENCY_UNAVAILABLE"}
        if status in expected_code and payload["code"] != expected_code[status]:
            raise ContractError("Health code contradicts the HTTP response status")


def main() -> None:
    """读取合同和可选的实际响应样本，执行校验并输出检查结果。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--spec", type=Path, default=SPEC)
    parser.add_argument("--responses", type=Path, help="JSON array of {path,status,body} actual responses")
    arguments = parser.parse_args()
    document = json.loads(arguments.spec.read_text(encoding="utf-8"))
    check_document(document)
    if arguments.responses:
        for captured_response in json.loads(arguments.responses.read_text(encoding="utf-8")):
            validate_response(document, captured_response["path"], captured_response["status"], captured_response["body"])
    print(json.dumps({"status": "PASS", "operations": len(list(operations(document)))}))


if __name__ == "__main__":
    main()
