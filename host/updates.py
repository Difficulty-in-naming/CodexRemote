import base64
import hashlib
import json
import os
import platform
import plistlib
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from urllib.parse import urlsplit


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
PROGRAM = "CodexRemote-Connect"
MAX_PACKAGE = 256 * 1024 * 1024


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


def release_digest(version, url):
    name = url.rsplit("/", 1)[1]
    api = f"https://api.github.com/repos/{REPOSITORY}/releases/tags/v{version}"
    try:
        with urllib.request.urlopen(api, timeout=12) as response:
            if response.geturl() != api:
                raise ValueError("发布信息来源不匹配。")
            release = json.load(response)
        if release["tag_name"] != "v"+version or release["draft"] or release["prerelease"]:
            raise ValueError("不是指定的正式版。")
        digests = [a.get("digest") for a in release["assets"]
                   if a["name"] == name and a["browser_download_url"] == url]
    except urllib.error.HTTPError as exc:
        if exc.code not in (403, 429):
            raise
        # Shared networks can exhaust GitHub's anonymous API quota.
        page = f"https://github.com/{REPOSITORY}/releases/expanded_assets/v{version}"
        with urllib.request.urlopen(page, timeout=12) as response:
            if response.geturl() != page:
                raise ValueError("发布附件来源不匹配。")
            html = response.read(1024 * 1024).decode()
        digests = re.findall(r'<clipboard-copy [^>]*aria-label="Copy to clipboard digest for '
                             + re.escape(name) + r'"[^>]*value="(sha256:[a-f0-9]{64})"', html)
    if len(digests) != 1 or not re.fullmatch("sha256:[a-f0-9]{64}", digests[0] or ""):
        raise ValueError("未找到对应安装包的 SHA-256 校验值。")
    return digests[0][7:]


def download_desktop(url, digest, archive):
    checksum = hashlib.sha256()
    with urllib.request.urlopen(url, timeout=30) as response, archive.open("xb") as output:
        source = urlsplit(response.geturl())
        if source.scheme != "https" or source.hostname not in ("github.com", "release-assets.githubusercontent.com"):
            raise ValueError("安装包下载来源不匹配。")
        while chunk := response.read(1024 * 1024):
            if output.tell() + len(chunk) > MAX_PACKAGE:
                raise ValueError("安装包过大。")
            checksum.update(chunk)
            output.write(chunk)
    if checksum.hexdigest() != digest:
        raise ValueError("安装包校验失败，请重新检查更新。")


def unpack_desktop(archive, folder, version):
    mac = sys.platform == "darwin"
    candidate = folder / (PROGRAM + (".app" if mac else ".exe"))
    with zipfile.ZipFile(archive) as bundle:
        if mac:
            if sum(item.file_size for item in bundle.infolist()) > MAX_PACKAGE:
                raise ValueError("Mac 应用过大。")
            for entry in bundle.infolist():
                if not entry.filename.startswith(candidate.name + "/") or ".." in entry.filename.split("/"):
                    raise ValueError("Mac 安装包目录异常。")
        else:
            entry = bundle.getinfo(candidate.name)
            if not 0 < entry.file_size <= MAX_PACKAGE:
                raise ValueError("连接程序大小异常。")
            with bundle.open(entry) as source, candidate.open("xb") as output:
                shutil.copyfileobj(source, output)
    exe = candidate
    if mac:
        # ditto preserves the framework symlinks inside a signed PyInstaller bundle.
        subprocess.run(["/usr/bin/ditto", "-x", "-k", archive, folder], check=True, timeout=60)
        info = plistlib.loads((candidate / "Contents/Info.plist").read_bytes())
        if (info["CFBundleIdentifier"] != "studio.minigames.codexremote.connect"
                or info["CFBundleShortVersionString"] != version):
            raise ValueError("Mac 应用身份或版本不匹配。")
        subprocess.run(["/usr/bin/codesign", "--verify", "--deep", "--strict", candidate], check=True, timeout=45)
        exe = candidate / "Contents/MacOS" / PROGRAM
    subprocess.run([exe, "--check", version], env=dict(os.environ, PYINSTALLER_RESET_ENVIRONMENT="1"),
                   check=True, timeout=45)
    return candidate


class DesktopUpdate:
    def __init__(self, version, url):
        self.version = version
        digest = release_digest(version, url)
        self.stage = tempfile.TemporaryDirectory(prefix=".codexremote-", dir=RELEASES, ignore_cleanup_errors=True)
        folder = Path(self.stage.name)
        archive = folder / "update.zip"
        download_desktop(url, digest, archive)
        self.candidate = unpack_desktop(archive, folder, version)
        self.verified = self.candidate.stat()
        archive.unlink()

    def install(self, live, original):
        if live.is_symlink() or not os.path.samestat(live.stat(), original):
            raise ValueError("连接程序已被替换，请重新打开后检查更新。")
        staged = self.candidate.stat()
        if (self.candidate.is_symlink() or not os.path.samestat(staged, self.verified)
                or staged.st_mtime_ns != self.verified.st_mtime_ns or staged.st_size != self.verified.st_size):
            raise ValueError("待安装的程序发生变化，请重新检查更新。")
        # Windows keeps the running EXE locked against deletion, but allows a rename.
        backup = live.with_name(live.name + ".previous")
        live.replace(backup)
        try:
            self.candidate.rename(live)
        except OSError:
            backup.rename(live)
            raise
        if backup.is_dir():
            shutil.rmtree(backup, ignore_errors=True)
        self.stage.cleanup()
