# 共享 protobuf 生成产物的启动一致性校验。
import hashlib
import json
from importlib.resources import files

from google.protobuf import descriptor_pb2

from lisops.ai.v1 import diagnosis_pb2


# 核对已加载 protobuf 描述符与生成清单，阻止共享协议和生成代码漂移。
def verified_source_sha256() -> str:
    manifest = json.loads(files("lisops_ai").joinpath("proto-generation.lock.json").read_text())
    descriptor = descriptor_pb2.FileDescriptorProto.FromString(diagnosis_pb2.DESCRIPTOR.serialized_pb)
    for message in descriptor.message_type:
        clear_implicit_json_names(message)
    actual = hashlib.sha256(descriptor.SerializeToString()).hexdigest()
    if actual != manifest["descriptorSha256"]:
        raise RuntimeError("AI protobuf fingerprint mismatch; regenerate the shared contract")
    return manifest["sourceSha256"]


# 递归移除生成器隐式补全的 JSON 名称，使不同生成环境的描述符指纹可比较。
def clear_implicit_json_names(message) -> None:
    for field in message.field:
        field.ClearField("json_name")
    for nested in message.nested_type:
        clear_implicit_json_names(nested)
