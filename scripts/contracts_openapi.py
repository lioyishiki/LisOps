#!/usr/bin/env python3
"""Check the implemented OpenAPI subset and actual JSON response shapes."""

import argparse
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SPEC = ROOT / "contracts/openapi/foundation-v1.openapi.json"
HTTP_METHODS = {"get", "post", "put", "patch", "delete", "head", "options"}


class ContractError(ValueError):
    pass


def resolve(document: dict, schema: dict) -> dict:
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
    for path, path_definition in document["paths"].items():
        for method, operation in path_definition.items():
            if method in HTTP_METHODS:
                yield path, method, operation


def response_schema(document: dict, operation: dict, status: str) -> dict:
    responses = operation["responses"]
    response = resolve(document, responses.get(status, responses["default"]))
    return response["content"]["application/json"]["schema"]


def check_document(document: dict) -> None:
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
    schema = resolve(document, schema)
    schema_type = schema.get("type")
    if schema_type not in {"object", "string", "integer", "number", "boolean", "null", "array"}:
        raise ContractError("Schema type is outside the supported OpenAPI subset")
    if schema_type == "object":
        if schema.get("additionalProperties") is not False:
            raise ContractError("Response objects must reject unexpected fields")
        if not set(schema.get("required", [])) <= set(schema.get("properties", {})):
            raise ContractError("Required property has no schema")
        for property_schema in schema["properties"].values():
            check_schema(document, property_schema)
    if schema_type == "array":
        check_schema(document, schema["items"])


def validate_instance(document: dict, schema: dict, payload, location: str = "response") -> None:
    schema = resolve(document, schema)
    schema_type = schema["type"]
    expected_types = {"object": dict, "string": str, "integer": int, "number": (int, float), "boolean": bool, "null": type(None), "array": list}
    if not isinstance(payload, expected_types[schema_type]):
        raise ContractError(f"{location}: expected {schema_type}")
    if schema_type in {"integer", "number"} and isinstance(payload, bool):
        raise ContractError(f"{location}: boolean is not a number")
    if "const" in schema and payload != schema["const"]:
        raise ContractError(f"{location}: constant differs")
    if "enum" in schema and payload not in schema["enum"]:
        raise ContractError(f"{location}: unsupported enum member")
    validate_constraints(document, schema, payload, location)


def validate_constraints(document: dict, schema: dict, payload, location: str) -> None:
    schema_type = schema["type"]
    if schema_type == "object":
        validate_object(document, schema, payload, location)
    elif schema_type == "string":
        if not schema.get("minLength", 0) <= len(payload) <= schema.get("maxLength", float("inf")):
            raise ContractError(f"{location}: invalid string length")
        if "pattern" in schema and not re.search(schema["pattern"], payload):
            raise ContractError(f"{location}: invalid string format")
    elif schema_type == "array":
        for index, element in enumerate(payload):
            validate_instance(document, schema["items"], element, f"{location}[{index}]")


def validate_object(document: dict, schema: dict, payload: dict, location: str) -> None:
    if not set(schema.get("required", [])) <= set(payload):
        raise ContractError(f"{location}: missing required fields")
    properties = schema["properties"]
    if schema.get("additionalProperties") is False and set(payload) - set(properties):
        raise ContractError(f"{location}: unexpected fields")
    for property_name, property_payload in payload.items():
        validate_instance(document, properties[property_name], property_payload, f"{location}.{property_name}")


def validate_response(document: dict, path: str, status: int, payload: dict) -> None:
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
