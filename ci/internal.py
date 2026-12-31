"""Prepare private desktop ZIPs locally, after verifying the public build."""
import json
import os
import shutil
import sys
import tempfile
import zipfile
from pathlib import Path

src = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(src))
from host.relay import invitation


def package(archive, out, profile):
    if set(profile) != {"url", "invite"}:
        raise ValueError("内部包只能包含中继地址和注册凭据。")
    out.mkdir(mode=0o700, exist_ok=True, parents=True)
    target = out / (archive.stem + "-internal.zip")
    with tempfile.TemporaryDirectory(dir=out) as folder:
        staged = Path(folder) / target.name
        shutil.copyfile(archive, staged)
        with zipfile.ZipFile(staged, "a") as bundle:
            programs = {"CodexRemote-Connect.exe", "CodexRemote-Connect.app/Contents/MacOS/CodexRemote-Connect"}
            if not programs.intersection(bundle.namelist()) or "internal-relay.json" in bundle.namelist():
                raise ValueError("请选择公开构建的电脑端 ZIP。")
            bundle.writestr("internal-relay.json", json.dumps(profile))
        with zipfile.ZipFile(staged) as bundle:
            if bundle.testzip() or json.loads(bundle.read("internal-relay.json")) != profile:
                raise ValueError("内部包校验失败。")
        staged.replace(target)
    return target


if __name__ == "__main__":
    if os.environ.get("CI") or os.environ.get("GITHUB_ACTIONS"):
        sys.exit("只能在管理电脑上生成内部包。")
    if len(sys.argv) < 2:
        sys.exit("用法：python ci/internal.py 电脑端公开构建.zip [...]")
    base = Path(os.environ["LOCALAPPDATA"]) if os.name == "nt" else Path.home() / "Library/Application Support"
    profile = invitation(base / "CodexRemote")
    for archive in sys.argv[1:]:
        print(package(Path(archive), src.parent / "build/internal", profile))
