import base64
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
