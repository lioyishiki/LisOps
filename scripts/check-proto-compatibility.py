"""协议兼容性检查入口：比较描述符与基线，检查字段删除保留规则和 RPC 签名。"""
import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

from google.protobuf import descriptor_pb2, descriptor_pool, message_factory

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "contracts/proto/lisops/ai/v1/diagnosis.proto"
BASELINE = ROOT / "contracts/proto/diagnosis.baseline.json"


def compiled_descriptor(source: Path):
    """在临时目录编译协议，读取消息描述符并自动清理产物。

    Args:
        source: 待编译的单个 .proto 源文件路径。

    Returns:
        编译描述符集合中的第一个 FileDescriptorProto。

    Raises:
        subprocess.CalledProcessError: protoc 无法编译指定协议源。
    """
    with tempfile.TemporaryDirectory(prefix="lisops-descriptor-") as directory:
        output = Path(directory) / "contract.pb"
        subprocess.run([sys.executable, "-m", "grpc_tools.protoc", f"-I{source.parent}",
                        f"--descriptor_set_out={output}", str(source)], check=True,
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        descriptor_set = descriptor_pb2.FileDescriptorSet.FromString(output.read_bytes())
        return descriptor_set.file[0]


def message_contract(message, prefix: str, contracts: dict) -> None:
    """递归提取消息、嵌套消息和枚举的线协议字段约束。

    Args:
        message: 待提取字段、保留范围及嵌套定义的 DescriptorProto。
        prefix: 当前消息所属的包名或父消息全名。
        contracts: 就地写入消息和嵌套枚举约束的合同字典。
    """
    name = f"{prefix}.{message.name}"
    contracts[name] = {
        "fields": {str(field.number): {
            "name": field.name, "type": field.type, "typeName": field.type_name,
            "label": field.label,
            "oneof": message.oneof_decl[field.oneof_index].name if field.HasField("oneof_index") else None,
        } for field in message.field},
        "reservedNames": list(message.reserved_name),
        "reservedRanges": [[span.start, span.end] for span in message.reserved_range],
    }
    for nested in message.nested_type:
        message_contract(nested, name, contracts)
    for enum in message.enum_type:
        contracts[f"{name}.{enum.name}"] = {"enum": {str(entry.number): entry.name for entry in enum.value}}


def descriptor_contract(descriptor) -> dict:
    """将完整描述符归一为可比较的包、消息和 RPC 合同。

    Args:
        descriptor: 包含包、消息和服务定义的 FileDescriptorProto。

    Returns:
        按包名、消息约束及 RPC 签名归一化的合同字典。
    """
    contracts = {}
    for message in descriptor.message_type:
        message_contract(message, descriptor.package, contracts)
    services = {service.name: {method.name: {
        "input": method.input_type, "output": method.output_type,
        "clientStreaming": method.client_streaming, "serverStreaming": method.server_streaming,
    } for method in service.method} for service in descriptor.service}
    return {"package": descriptor.package, "messages": contracts, "services": services}


def reserved(message: dict, number: int) -> bool:
    """判断字段编号是否位于消息已保留的半开区间。

    Args:
        message: 含 reservedRanges 的已归一化消息约束。
        number: 待检查是否被保留的 protobuf 字段编号。

    Returns:
        编号落在任意已保留半开区间时为 True。
    """
    return any(start <= number < end for start, end in message["reservedRanges"])


def check_message(name: str, previous: dict, current: dict) -> list[str]:
    """检查字段重用、删除保留及枚举变化，返回所有不兼容项。

    Args:
        name: 用于不兼容诊断的消息或嵌套枚举全名。
        previous: 基线消息或枚举的字段、保留和类型约束。
        current: 候选消息或枚举的对应约束。

    Returns:
        字段复用、未保留删除或枚举漂移的不兼容说明列表；兼容时为空。
    """
    if "enum" in previous:
        return [f"{name}: enum changed"] if previous != current else []
    violations = []
    for number, field in previous["fields"].items():
        replacement = current["fields"].get(number)
        if replacement is not None and replacement != field:
            violations.append(f"{name}: incompatible or reused field number {number}")
        elif replacement is None and (not reserved(current, int(number)) or
                                      field["name"] not in current["reservedNames"]):
            violations.append(f"{name}: removed field {number} must reserve number and name")
    for number, field in current["fields"].items():
        if reserved(previous, int(number)) or field["name"] in previous["reservedNames"]:
            violations.append(f"{name}: reserved field reused {number}")
    # 已有保留区间和名称也属于兼容性约束，不能通过删掉保留声明重新使用。
    for start, end in previous["reservedRanges"]:
        if not any(new_start <= start and end <= new_end for new_start, new_end in current["reservedRanges"]):
            violations.append(f"{name}: existing reservation removed")
    if not set(previous["reservedNames"]).issubset(current["reservedNames"]):
        violations.append(f"{name}: existing reserved name removed")
    return violations


def compatibility_violations(baseline: dict, candidate: dict) -> list[str]:
    """比较候选协议与基线，汇总包名、服务和消息的不兼容变化。

    Args:
        baseline: 需要保持兼容的基线合同字典。
        candidate: 待判断的候选合同字典。

    Returns:
        包、RPC 签名及消息约束的全部不兼容说明。
    """
    violations = []
    if baseline["package"] != candidate["package"] or baseline["services"] != candidate["services"]:
        violations.append("Package or RPC signature changed")
    for name, previous in baseline["messages"].items():
        if name not in candidate["messages"]:
            violations.append(f"Message removed: {name}")
        else:
            violations.extend(check_message(name, previous, candidate["messages"][name]))
    return violations


def self_test() -> dict:
    """用临时协议验证可选字段扩展和字段删除规则，并检查旧解析器兼容性。

    Returns:
        各可选扩展、保留删除、字段复用和旧解析器场景的通过标记。

    Raises:
        AssertionError: 实际兼容性决定或旧解析器读取结果与场景预期不一致。
    """
    source = SOURCE.read_text(encoding="utf-8")
    baseline_descriptor = compiled_descriptor(SOURCE)
    baseline = descriptor_contract(baseline_descriptor)
    variants = {
        "optional_addition": (source.replace("string host_id = 3;", "string host_id = 3;\n  string optional_hint = 100;"), True),
        "reserved_removal": (source.replace("string host_id = 3;", 'reserved 3;\n  reserved "host_id";'), True),
        "unreserved_removal": (source.replace("string host_id = 3;", ""), False),
        "number_reuse": (source.replace("string host_id = 3;", "int64 renamed_host = 3;"), False),
    }
    checks = {}
    with tempfile.TemporaryDirectory(prefix="lisops-compat-") as directory:
        for name, (text, expected) in variants.items():
            candidate = Path(directory) / "diagnosis.proto"
            candidate.write_text(text, encoding="utf-8")
            descriptor = compiled_descriptor(candidate)
            passed = not compatibility_violations(baseline, descriptor_contract(descriptor))
            if passed != expected:
                raise AssertionError(f"Unexpected compatibility decision: {name}")
            checks[name] = "PASS"
            if name == "optional_addition":
                old_pool, new_pool = descriptor_pool.DescriptorPool(), descriptor_pool.DescriptorPool()
                old_pool.Add(baseline_descriptor)
                new_pool.Add(descriptor)
                old_type = message_factory.GetMessageClass(old_pool.FindMessageTypeByName("lisops.ai.v1.DiagnoseRequest"))
                new_type = message_factory.GetMessageClass(new_pool.FindMessageTypeByName("lisops.ai.v1.DiagnoseRequest"))
                old_request = old_type.FromString(new_type(host_id="synthetic-host", optional_hint="future").SerializeToString())
                assert old_request.host_id == "synthetic-host"
                checks["old_parser_accepts_optional"] = "PASS"
    return checks


def main() -> None:
    """解析命令行，执行兼容性检查或显式更新基线，并按需运行自检。

    Raises:
        SystemExit: 候选协议存在与基线不兼容的变化，错误文本列出冲突项。
    """
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline", type=Path, default=BASELINE)
    parser.add_argument("--candidate", type=Path, default=SOURCE)
    parser.add_argument("--write-baseline", action="store_true")
    parser.add_argument("--self-test", action="store_true")
    arguments = parser.parse_args()
    candidate = descriptor_contract(compiled_descriptor(arguments.candidate.resolve()))
    if arguments.write_baseline:
        arguments.baseline.write_text(json.dumps(candidate, indent=2) + "\n", encoding="utf-8")
    else:
        violations = compatibility_violations(json.loads(arguments.baseline.read_text()), candidate)
        if violations:
            raise SystemExit("\n".join(violations))
    print(json.dumps(self_test() if arguments.self_test else {"compatibility": "PASS"}))


if __name__ == "__main__":
    main()
