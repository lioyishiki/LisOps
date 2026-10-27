"""共享 protobuf 生成产物的启动一致性校验。"""
import hashlib
import json
from importlib.resources import files

from google.protobuf import descriptor_pb2

from lisops.ai.v1 import diagnosis_pb2


def verified_source_sha256() -> str:
    """核对已加载 protobuf 描述符与生成清单，阻止共享协议和生成代码漂移。

    Returns:
        与已加载描述符匹配的协议源文件 SHA-256 摘要。

    Raises:
        RuntimeError: 当前 protobuf 描述符摘要与生成清单不一致。
    """
    manifest = json.loads(files("lisops_ai").joinpath("proto-generation.lock.json").read_text())
    descriptor = descriptor_pb2.FileDescriptorProto.FromString(diagnosis_pb2.DESCRIPTOR.serialized_pb)
    for message in descriptor.message_type:
        clear_implicit_json_names(message)
    actual = hashlib.sha256(descriptor.SerializeToString()).hexdigest()
    if actual != manifest["descriptorSha256"]:
        raise RuntimeError("AI protobuf fingerprint mismatch; regenerate the shared contract")
    return manifest["sourceSha256"]


def clear_implicit_json_names(message) -> None:
    """递归移除生成器隐式补全的 JSON 名称，使不同生成环境的描述符指纹可比较。

    Args:
        message: 需要就地归一化的 DescriptorProto，含可选嵌套消息。
    """
    for field in message.field:
        field.ClearField("json_name")
    for nested in message.nested_type:
        clear_implicit_json_names(nested)
