"""Publish a reviewed main build. Run locally, never inside a public workflow."""
import json
import os
import re
import shlex
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path


def output(*args):
    return subprocess.check_output(args, encoding="utf8").strip()


repo = "Difficulty-in-naming/CodexRemote"
verify = """
import os, subprocess, sys, tempfile, zipfile
from pathlib import Path
def run(*cmd):
    subprocess.run(cmd, check=True, stdin=subprocess.DEVNULL, stdout=sys.stderr)
with tempfile.TemporaryDirectory(dir=os.environ["CI_ROOT"]) as tmp:
    os.chdir(tmp)
    run("git", "init", "-q", "src")
    os.chdir("src")
    run("git", "fetch", "--quiet", "--depth=1", "https://github.com/"+repo+".git", "refs/heads/main")
    run("git", "checkout", "-q", "--detach", "FETCH_HEAD")
    if subprocess.check_output(["git","rev-parse","HEAD"]).decode().strip() != sha or subprocess.check_output(["git","status","--porcelain"]):
        sys.exit("Signing checkout mismatch")
    # Keep the new image dependency local to the verified signing workspace.
    deps = Path(tmp) / "deps"
    pillow = next(row for row in Path("ci/requirements.txt").read_text().splitlines() if row.startswith("pillow=="))
    run("python", "-m", "pip", "install", "--only-binary=:all:", "--target", str(deps), pillow)
    os.environ["PYTHONPATH"] = str(deps)
    run("python", "test_connection.py")
    run("pwsh", "-NoProfile", "-File", "build.ps1", "-AndroidOnly", "-Sdk", os.environ["ANDROID_HOME"])
    unsigned = Path("../build/CodexRemote-unsigned.apk")
    artifact = Path("../build/actions.apk")
    artifact.write_bytes(sys.stdin.buffer.read())
    with zipfile.ZipFile(unsigned) as local, zipfile.ZipFile(artifact) as remote:
        if sorted(local.namelist()) != sorted(remote.namelist()):
            sys.exit("APK contents differ")
        for name in local.namelist():
            if local.read(name) != remote.read(name):
                sys.exit("Different APK entry: "+name)
    run("python", "ci/sign_release.py")
    sys.stdout.buffer.write(next(unsigned.parent.glob("CodexRemote-[0-9]*.apk")).read_bytes())
"""


def prepare(run_id):
    if not re.fullmatch("[0-9]+",run_id):
        raise ValueError("Invalid Actions run ID")
    os.chdir(Path(__file__).resolve().parents[1])
    sha = output("git", "rev-parse", "HEAD")
    run = json.loads(output("gh", "api", f"repos/{repo}/actions/runs/{run_id}"))
    if (output("git", "status", "--porcelain") or run["head_sha"] != sha or run["head_branch"] != "main"
            or run["path"] != ".github/workflows/build.yml" or run["event"] not in ("push", "workflow_dispatch")
            or run["conclusion"] != "success" or run["head_repository"]["full_name"] != repo):
        sys.exit("Expected a successful main build matching the clean checkout")
    version = ET.parse("android/AndroidManifest.xml").getroot().attrib["{http://schemas.android.com/apk/res/android}versionName"]
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        sys.exit("Invalid release version")
    out = Path("../build") / run_id
    subprocess.run(["gh", "run", "download", run_id, "-R", repo, "--dir", out], check=True)
    prefix = f"CodexRemote-{version}"
    archives = [out/target/f"{prefix}-{target}.zip" for target in ("Windows-x64", "macOS-arm64", "macOS-x86_64")]
    for archive in archives:
        with zipfile.ZipFile(archive) as z:
            path = "CodexRemote-Connect.exe" if archive == archives[0] else "CodexRemote-Connect.app/Contents/MacOS/CodexRemote-Connect"
            if not z.getinfo(path).file_size or z.testzip():
                sys.exit(f"Invalid archive: {archive}")

    # The signing host pulls only the reviewed commit. No GitHub token or private key crosses SSH.
    env = {key: os.environ[key] for key in ("CI_ROOT", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SIGNING_PROFILE")}
    env["PATH"] = os.environ["CI_BIN"] + ":" + env["JAVA_HOME"] + "/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
    command = shlex.join(["env", *(f"{k}={v}" for k,v in env.items()), "python3", "-c",
                          f"repo={repo!r};sha={sha!r}\n"+verify])
    signed = out / (prefix+".apk")
    with (out/"Android-signing-input/CodexRemote-unsigned.apk").open("rb") as f:
        data = subprocess.check_output(["ssh", "-o", "BatchMode=yes", os.environ["SIGN_HOST"], command], stdin=f)
    if not data.startswith(b"PK"):
        sys.exit("No signed APK received")
    signed.write_bytes(data)
    return version, sha, signed, archives


if __name__ == "__main__":
    if len(sys.argv) != 2 or not re.fullmatch("[0-9]+", sys.argv[1]):
        sys.exit("Usage: python ci/publish.py RUN_ID")
    run_id = sys.argv[1]
    version, sha, signed, archives = prepare(run_id)
    notes = f"""Android 手机安装 **{signed.name}**，电脑按系统选择一个 ZIP，解压后打开连接程序扫码。

- Windows 64 位：Windows-x64
- Mac：苹果芯片选 macOS-arm64，Intel 选 macOS-x86_64。应用采用本地签名，未公证。请先核对来源，再在「系统设置 → 隐私与安全性」中单独允许打开。
- 请勿分享配对二维码，也不要把连接端口开放到公网。

[安装与使用说明](https://github.com/{repo}/blob/v{version}/README.md) · [构建记录](https://github.com/{repo}/actions/runs/{run_id})"""
    subprocess.run(["gh", "release", "create", f"v{version}", "-R", repo, "--target", sha, "--title",
                f"Codex 远程 {version}", "--notes", notes, signed, *archives], check=True)
