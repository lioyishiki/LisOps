"""从显式用户设置选择 Maven 镜像，不复制其中的认证内容。"""
from pathlib import Path
import urllib.parse
import xml.etree.ElementTree as ET

from verify_infrastructure import VerificationFailure


# 读取忽略 XML 命名空间的可选设置文本，缺失时返回空字符串。
def setting_text(parent, name):
    node = parent.find("{*}" + name)
    return node.text.strip() if node is not None and node.text else ""


# 从用户显式设置选择唯一镜像，仅生成镜像路由并返回日志脱敏值，不复制认证内容。
def explicit_mirror_settings(source: Path):
    try:
        settings = ET.parse(source).getroot()
    except (OSError, ET.ParseError):
        raise VerificationFailure("EXPLICIT_MAVEN_SETTINGS_UNREADABLE") from None
    configured_mirrors = [mirror for mirror in settings.findall("./{*}mirrors/{*}mirror")
                          if setting_text(mirror, "blocked") != "true"]
    mirrors = [mirror for mirror in configured_mirrors
               if setting_text(mirror, "mirrorOf") in ("*", "external:*", "central")]
    if mirrors:
        candidates = [(setting_text(mirror, "id"), setting_text(mirror, "url")) for mirror in mirrors]
    else:
        active = {node.text.strip() for node in settings.findall("./{*}activeProfiles/{*}activeProfile") if node.text}
        profiles = [profile for profile in settings.findall("./{*}profiles/{*}profile")
                    if setting_text(profile, "id") in active
                    or (not active and profile.find("./{*}activation/{*}activeByDefault") is not None
                        and profile.findtext("./{*}activation/{*}activeByDefault") == "true")]
        candidates = [(setting_text(repository, "id"), setting_text(repository, "url"))
                      for profile in profiles for repository in profile.findall("./{*}repositories/{*}repository")]
    if not candidates or len({url for _, url in candidates}) != 1:
        raise VerificationFailure("EXPLICIT_MAVEN_MIRROR_SELECTION_REQUIRED")
    identity, url = candidates[0]
    if any(setting_text(mirror, "url") != url for mirror in configured_mirrors):
        raise VerificationFailure("EXPLICIT_MAVEN_MIRROR_SELECTION_REQUIRED")
    parsed = urllib.parse.urlsplit(url)
    if not identity or "${" in url or parsed.scheme not in ("http", "https") or not parsed.netloc or parsed.username or parsed.password or parsed.query or parsed.fragment:
        raise VerificationFailure("EXPLICIT_MAVEN_MIRROR_ENDPOINT_INVALID")
    global_settings = ET.Element("settings", xmlns="http://maven.apache.org/SETTINGS/1.2.0")
    mirror = ET.SubElement(ET.SubElement(global_settings, "mirrors"), "mirror")
    for name, text in (("id", identity), ("mirrorOf", "*"), ("url", url)):
        ET.SubElement(mirror, name).text = text
    secrets = {setting_text(server, field) for server in settings.findall("./{*}servers/{*}server")
               for field in ("password", "passphrase") if setting_text(server, field)}
    secrets.add(url)
    return ET.tostring(global_settings, encoding="unicode") + "\n", secrets
