"""Read publishable text without printing its contents."""

import json
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GENERATED_DIRECTORIES = {".git", ".venv", "node_modules", "target", ".build", "dist", "__pycache__"}


def text_content(content: bytes):
    if b"\x00" in content:
        return None
    try:
        return content.decode("utf-8-sig")
    except UnicodeDecodeError:
        return None


def index_documents():
    listing = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, capture_output=True, check=True).stdout
    for encoded_path in listing.split(b"\x00"):
        if not encoded_path:
            continue
        relative_path = encoded_path.decode("utf-8")
        content = subprocess.run(["git", "show", f":{relative_path}"], cwd=ROOT, capture_output=True, check=True).stdout
        yield relative_path, text_content(content)


def directory_documents(directory: Path):
    if not directory.is_dir():
        raise SystemExit("The requested scan directory does not exist")
    for candidate in sorted(directory.resolve().rglob("*")):
        if not candidate.is_file() or candidate.is_symlink():
            continue
        relative_path = candidate.relative_to(directory.resolve())
        if GENERATED_DIRECTORIES.intersection(relative_path.parts):
            continue
        yield relative_path.as_posix(), text_content(candidate.read_bytes())


def selected_documents(arguments):
    if arguments.file:
        return [(arguments.file.name, text_content(arguments.file.read_bytes()))]
    return directory_documents(arguments.directory) if arguments.directory else index_documents()


def scan_report(documents, inspect) -> dict:
    findings = []
    files_scanned = 0
    for relative_path, content in documents:
        if content is None:
            continue
        files_scanned += 1
        findings.extend({"path": relative_path, "reason": reason} for reason in inspect(relative_path, content))
    return {"status": "FAIL" if findings else "PASS", "filesScanned": files_scanned, "findings": findings}


def write_report(report: dict, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False))
