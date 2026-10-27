"""Python RPC 合同生成入口：使用与 Java 共享的协议源生成桩代码并核对锁定清单。"""
import argparse
import hashlib
import importlib.metadata
import json
import subprocess
import sys
import tempfile
from pathlib import Path

from google.protobuf import descriptor_pb2

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "contracts/proto/lisops/ai/v1/diagnosis.proto"
TARGET = ROOT / "lisops-ai-service/src"
MANIFEST = ROOT / "contracts/proto/generation.lock.json"


def generate(destination: Path) -> None:
    """校验生成器版本，在目标目录生成 Python RPC 桩和描述符。

    Args:
        destination: 本次 protoc 输出 Python 桩和描述符的目标目录。

    Raises:
        SystemExit: 已安装 grpcio-tools 的版本不等于锁定版本。
        subprocess.CalledProcessError: protoc 生成 Python 桩或描述符失败。
    """
    if importlib.metadata.version("grpcio-tools") != "1.84.0":
        raise SystemExit("grpcio-tools must match 1.84.0")
    subprocess.run([sys.executable, "-m", "grpc_tools.protoc",
                    f"-I{ROOT / 'contracts/proto'}", f"--python_out={destination}",
                    f"--grpc_python_out={destination}",
                    f"--descriptor_set_out={destination / 'contract.pb'}", str(SOURCE)], check=True)


def clear_implicit_json_names(message) -> None:
    """递归清除隐式 JSON 字段名，归一描述符后计算合同摘要。

    Args:
        message: 需要就地清理 json_name 的消息 DescriptorProto。
    """
    for field in message.field:
        field.ClearField("json_name")
    for nested in message.nested_type:
        clear_implicit_json_names(nested)


def main() -> None:
    """在临时目录生成协议产物，检查或更新桩代码与版本摘要清单。

    Raises:
        SystemExit: 生成器版本不匹配，或只读检查发现桩代码、描述符或摘要清单漂移。
    """
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    arguments = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="lisops-proto-") as directory:
        generated = Path(directory)
        generate(generated)
        hashes = {}
        for generated_file in sorted(generated.rglob("*.py")):
            relative = generated_file.relative_to(generated)
            hashes[relative.as_posix()] = hashlib.sha256(generated_file.read_text(encoding="utf-8").encode("utf-8")).hexdigest()
            if arguments.check:
                if not (TARGET / relative).is_file() or (TARGET / relative).read_text(encoding="utf-8") != generated_file.read_text(encoding="utf-8"):
                    raise SystemExit(f"Generated stub drift: {relative}")
            else:
                (TARGET / relative).parent.mkdir(parents=True, exist_ok=True)
                (TARGET / relative).write_bytes(generated_file.read_bytes())
        descriptor = descriptor_pb2.FileDescriptorSet.FromString((generated / "contract.pb").read_bytes()).file[0]
        for message in descriptor.message_type:
            clear_implicit_json_names(message)
        manifest = {"schemaVersion": 1, "source": SOURCE.relative_to(ROOT).as_posix(),
                    "sourceSha256": hashlib.sha256(SOURCE.read_text(encoding="utf-8").encode("utf-8")).hexdigest(),
                    "textNormalization": "UTF-8 LF",
                    "descriptorSha256": hashlib.sha256(descriptor.SerializeToString()).hexdigest(),
                    "pythonGrpcTools": "1.84.0", "protoc": "35.1", "javaProtobuf": "4.35.1",
                    "javaGrpc": "1.84.0", "pythonGeneratedSha256": hashes}
        if arguments.check:
            if (json.loads(MANIFEST.read_text()) != manifest or
                    json.loads((TARGET / "lisops_ai/proto-generation.lock.json").read_text()) != manifest):
                raise SystemExit("Proto generation manifest drift")
        else:
            MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
            (TARGET / "lisops_ai/proto-generation.lock.json").write_bytes(MANIFEST.read_bytes())
    print("Protocol generation check PASS" if arguments.check else "Protocol stubs generated")


if __name__ == "__main__":
    main()
