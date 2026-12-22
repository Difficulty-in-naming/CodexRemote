import base64
import platform
import urllib.error
import urllib.request
import re
import sys
from pathlib import Path


RELEASES = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).resolve().parents[2]/"build"
if sys.platform == "darwin" and getattr(sys, "frozen", False):
    RELEASES = Path(sys.executable).parents[3]  # Beside the .app, outside Contents/MacOS.


def update_package(req, release=False):
    # Clients predating the channel flag checked for preview builds only.
    suffix = "" if release else "-preview"
    versions = {}
    for path in RELEASES.glob(f"CodexRemote-*{suffix}.apk"):
        match = re.fullmatch(r"CodexRemote-(\d{1,6}\.\d{1,6}\.\d{1,6})" + suffix + r"\.apk", path.name)
        if match and path.is_file() and not path.is_symlink():
            versions[match[1]] = path
    if not versions:
        raise ValueError(f"请将{'正式版' if release else '测试版'} APK 放在电脑连接程序旁。")
    latest = max(versions, key=lambda v: tuple(map(int, v.split("."))))
    packet = dict(type="update", version=latest)
    if req["op"] == "downloadUpdate":
        if req.get("version") != latest:
            raise ValueError("安装包已变化，请重新检查更新。")
        with versions[latest].open("rb") as f:
            apk = f.read(8*1024*1024+1)
        if not 0 < len(apk) <= 8*1024*1024:
            raise ValueError("安装包大小异常，请在电脑上检查 APK。")
        packet["apk"] = base64.b64encode(apk).decode("ascii")
    return packet


REPOSITORY = "Difficulty-in-naming/CodexRemote"
RELEASE_PAGE = f"https://github.com/{REPOSITORY}/releases/latest"


def desktop_release(location, current, target):
    match = re.fullmatch(re.escape(f"https://github.com/{REPOSITORY}/releases/tag/v")
                         + r"(\d{1,6}\.\d{1,6}\.\d{1,6})/?", location)
    if not match:
        raise ValueError("GitHub 未返回有效的正式版本。")
    version = match[1]
    if tuple(map(int, version.split("."))) <= tuple(map(int, current.split("."))):
        return version, None
    name = f"CodexRemote-{version}-{target}.zip"
    return version, f"https://github.com/{REPOSITORY}/releases/download/v{version}/{name}"


def check_desktop(current):
    if sys.platform == "darwin" and platform.machine() != "arm64":
        raise ValueError("新版 Mac 连接程序仅支持 Apple 芯片。")
    target = "macOS-arm64" if sys.platform == "darwin" else "Windows-x64"

    def head(url):
        req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": f"CodexRemote/{current}"})
        with urllib.request.urlopen(req, timeout=12) as response:
            return response.geturl()

    # The public latest-release redirect doesn't require an API token or a JSON API quota.
    try:
        version, url = desktop_release(head(RELEASE_PAGE), current, target)
        if url:
            try:
                head(url)
            except urllib.error.HTTPError as exc:
                if exc.code == 404:
                    raise ValueError(f"{version} 的 {target} 安装包尚未发布，请稍后再试。") from exc
                raise
        return version, url
    except urllib.error.HTTPError as exc:
        if exc.code in (403, 429):
            raise ValueError("GitHub 请求受限，请稍后再试。") from exc
        raise ValueError(f"GitHub 返回 {exc.code}，请检查发布页。") from exc
    except OSError as exc:
        raise ValueError("无法读取 GitHub 版本信息，请检查网络。") from exc
