"""Exercise the updater against the ZIP just built for this platform."""
import hashlib
import io
import json
import sys
import tempfile
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent / "host"))
import updates
from server import VERSION


mac = sys.platform == "darwin"
target = "macOS-arm64" if mac else "Windows-x64"
tag = updates.RELEASE_PAGE.removesuffix("latest") + "tag/v" + VERSION
_, url = updates.desktop_release(tag, "0.0.0", target)
archive = updates.RELEASES / url.rsplit("/", 1)[1]
with archive.open("rb") as package:
    digest = "sha256:" + hashlib.file_digest(package, "sha256").hexdigest()
asset = dict(name=archive.name, browser_download_url=url, digest=digest)
release = dict(tag_name="v"+VERSION, draft=False, prerelease=False, assets=[asset])


def fetch(location, timeout):
    if location == url:
        response = archive.open("rb")
    else:
        assert location == f"https://api.github.com/repos/{updates.REPOSITORY}/releases/tags/v{VERSION}"
        response = io.BytesIO(json.dumps(release).encode())
    response.geturl = lambda: location
    return response


with tempfile.TemporaryDirectory() as tmp, patch.object(updates.urllib.request, "urlopen", fetch):
    home = Path(tmp)
    updates.RELEASES = home
    live = home / (updates.PROGRAM + (".app" if mac else ".exe"))
    if mac:
        live.mkdir()
    else:
        live.touch()
    original = live.stat()
    profile = home / "internal-relay.json"
    profile.write_text("unchanged")
    with patch.dict(asset, digest="sha256:" + "0"*64):
        try:
            updates.DesktopUpdate(VERSION, url)
        except ValueError as exc:
            assert "校验失败" in str(exc)
        else:
            raise AssertionError("Accepted wrong package digest")
    update = updates.DesktopUpdate(VERSION, url)
    rename = Path.rename

    def fail_install(path, dest):
        if path == update.candidate:
            raise PermissionError("busy")
        return rename(path, dest)

    with patch.object(Path, "rename", fail_install):
        try:
            update.install(live, original)
        except PermissionError:
            assert live.stat().st_ino == original.st_ino
        else:
            raise AssertionError("Expected rollback")
    update.install(live, original)
    exe = live / "Contents/MacOS" / updates.PROGRAM if mac else live
    assert exe.stat().st_size > 0 and profile.read_text() == "unchanged"
    print("OK: release digest, packaged startup, rollback, install and profile preservation", target, VERSION)
