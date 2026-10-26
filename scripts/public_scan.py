"""公开内容扫描基础模块：读取待发布文本并输出仅含路径和规则名称的报告。"""

import json
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
GENERATED_DIRECTORIES = {".git", ".venv", "node_modules", "target", ".build", "dist", "__pycache__"}


def text_content(content: bytes):
    """只解码有效 UTF-8 文本，跳过二进制和不可解码内容。

    Args:
        content: 从暂存区或文件系统读取的原始字节。

    Returns:
        UTF-8 文本；含空字节或不能按 UTF-8 解码时返回 None。
    """
    if b"\x00" in content:
        return None
    try:
        return content.decode("utf-8-sig")
    except UnicodeDecodeError:
        return None


def index_documents():
    """逐项读取 Git 暂存版本，使发布检查针对实际即将提交的内容。

    Yields:
        Git 暂存版本的相对路径与文本二元组；二进制内容对应 None。

    Raises:
        subprocess.CalledProcessError: 列出暂存路径或读取指定暂存版本失败。
    """
    listing = subprocess.run(["git", "ls-files", "-z"], cwd=ROOT, capture_output=True, check=True).stdout
    for encoded_path in listing.split(b"\x00"):
        if not encoded_path:
            continue
        relative_path = encoded_path.decode("utf-8")
        content = subprocess.run(["git", "show", f":{relative_path}"], cwd=ROOT, capture_output=True, check=True).stdout
        yield relative_path, text_content(content)


def directory_documents(directory: Path):
    """遍历指定目录的普通文件，跳过链接和依赖构建目录。

    Args:
        directory: 需要递归扫描的目录，链接及依赖构建目录会跳过。

    Yields:
        目录相对路径和可解码文本的二元组，二进制内容对应 None。

    Raises:
        SystemExit: 指定目录不存在或不是目录。
    """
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
    """按参数选择单文件、目录或 Git 暂存区作为扫描来源。

    Args:
        arguments: 含 file 和 directory 可选属性的 argparse 命令行参数。

    Returns:
        按单文件、目录或暂存区选出的可迭代路径与文本二元组。
    """
    if arguments.file:
        return [(arguments.file.name, text_content(arguments.file.read_bytes()))]
    return directory_documents(arguments.directory) if arguments.directory else index_documents()


def scan_report(documents, inspect) -> dict:
    """调用检查规则并汇总原因代码，不把原始文件内容写入报告。

    Args:
        documents: 相对路径与文本二元组的可迭代序列，文本可为 None。
        inspect: 接收文件相对路径和文本、返回原因码列表的规则函数。

    Returns:
        含通过状态、已扫描文本数量及路径和原因码命中的报告字典。
    """
    findings = []
    files_scanned = 0
    for relative_path, content in documents:
        if content is None:
            continue
        files_scanned += 1
        findings.extend({"path": relative_path, "reason": reason} for reason in inspect(relative_path, content))
    return {"status": "FAIL" if findings else "PASS", "filesScanned": files_scanned, "findings": findings}


def write_report(report: dict, destination: Path) -> None:
    """创建报告目录并保存结构化检查结果。

    Args:
        report: 不包含原始秘密内容的结构化扫描结果。
        destination: 写入扫描报告的 JSON 文件路径。
    """
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False))
