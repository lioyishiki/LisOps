"""Generate Python stubs from the same source Maven compiles for Java."""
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
    if importlib.metadata.version("grpcio-tools") != "1.84.0":
        raise SystemExit("grpcio-tools must match 1.84.0")
    subprocess.run([sys.executable, "-m", "grpc_tools.protoc",
                    f"-I{ROOT / 'contracts/proto'}", f"--python_out={destination}",
                    f"--grpc_python_out={destination}",
                    f"--descriptor_set_out={destination / 'contract.pb'}", str(SOURCE)], check=True)


def clear_implicit_json_names(message) -> None:
    for field in message.field:
        field.ClearField("json_name")
    for nested in message.nested_type:
        clear_implicit_json_names(nested)


def main() -> None:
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
