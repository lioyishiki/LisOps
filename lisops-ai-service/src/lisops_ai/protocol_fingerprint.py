import hashlib
import json
from importlib.resources import files

from google.protobuf import descriptor_pb2

from lisops.ai.v1 import diagnosis_pb2


def verified_source_sha256() -> str:
    manifest = json.loads(files("lisops_ai").joinpath("proto-generation.lock.json").read_text())
    descriptor = descriptor_pb2.FileDescriptorProto.FromString(diagnosis_pb2.DESCRIPTOR.serialized_pb)
    for message in descriptor.message_type:
        clear_implicit_json_names(message)
    actual = hashlib.sha256(descriptor.SerializeToString()).hexdigest()
    if actual != manifest["descriptorSha256"]:
        raise RuntimeError("AI protobuf fingerprint mismatch; regenerate the shared contract")
    return manifest["sourceSha256"]


def clear_implicit_json_names(message) -> None:
    for field in message.field:
        field.ClearField("json_name")
    for nested in message.nested_type:
        clear_implicit_json_names(nested)
