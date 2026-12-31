"""Publish a reviewed main build. Run locally, never inside a public workflow."""
import json
import os
import re
import shlex
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from contextlib import contextmanager
from pathlib import Path

if __package__:
    from .artifacts import install
else:
    from artifacts import install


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
    # Keep the runtime dependencies local to the verified signing workspace.
    deps = Path(tmp) / "deps"
    runtime = [row for row in Path("ci/requirements.txt").read_text().splitlines() if row.startswith(("pillow==","websockets==","av=="))]
    run("python", "-m", "pip", "install", "--only-binary=:all:", "--target", str(deps), *runtime)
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


desktop = {
    "Windows-x64": "CodexRemote-Connect.exe",
    "macOS-arm64": "CodexRemote-Connect.app/Contents/MacOS/CodexRemote-Connect",
}


def api(path):
    return json.loads(output("gh", "api", f"repos/{repo}/{path}"))


@contextmanager
def download(run_id, name, out, filename):
    # A retry must never pick up a stale file from another download.
    with tempfile.TemporaryDirectory(dir=out) as folder:
        subprocess.run(["gh", "run", "download", run_id, "-R", repo, "-n", name, "-D", folder], check=True)
        yield Path(folder) / filename


def sign(sha, unsigned, signed):
    # The signing host pulls only the reviewed commit. No GitHub token or private key crosses SSH.
    env = {key: os.environ[key] for key in ("CI_ROOT", "JAVA_HOME", "ANDROID_HOME", "ANDROID_SIGNING_PROFILE")}
    env["PATH"] = os.environ["CI_BIN"] + ":" + env["JAVA_HOME"] + "/bin:/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
    command = shlex.join(["env", *(f"{k}={v}" for k,v in env.items()), "python3", "-c",
                          f"repo={repo!r};sha={sha!r}\n"+verify])
    with unsigned.open("rb") as f:
        data = subprocess.check_output(["ssh", "-o", "BatchMode=yes", os.environ["SIGN_HOST"], command], stdin=f)
    if not data.startswith(b"PK"):
        sys.exit("No signed APK received")
    signed.write_bytes(data)


def ready_jobs(run_id, pending):
    deadline = time.monotonic() + 20*60
    pending = set(pending)
    while pending:
        jobs = api(f"actions/runs/{run_id}/jobs")["jobs"]
        for job in jobs:
            name = job["name"]
            if name not in pending or job["status"] != "completed":
                continue
            pending.remove(name)
            if job["conclusion"] == "success":
                yield name
            elif name == "android":
                sys.exit("Android build did not succeed")
            else:
                print(f"Not published: {name} ({job['conclusion']})", file=sys.stderr)
        if pending:
            if time.monotonic() >= deadline:
                sys.exit("Still pending, rerun to resume: " + ", ".join(sorted(pending)))
            time.sleep(12)


def publish(run_id):
    os.chdir(Path(__file__).resolve().parents[1])
    sha = output("git", "rev-parse", "HEAD")
    run = api(f"actions/runs/{run_id}")
    if (output("git", "status", "--porcelain") or run["head_sha"] != sha or run["head_branch"] != "main"
            or run["path"] != ".github/workflows/build.yml" or run["event"] not in ("push", "workflow_dispatch")
            or run["head_repository"]["full_name"] != repo or api("commits/main")["sha"] != sha):
        sys.exit("Expected a main build matching the clean checkout")
    version = ET.parse("android/AndroidManifest.xml").getroot().attrib["{http://schemas.android.com/apk/res/android}versionName"]
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+", version):
        sys.exit("Invalid release version")
    tag = "v"+version
    prefix = "CodexRemote-"+version
    out = Path("../build")
    out.mkdir(parents=True, exist_ok=True)
    signed = out / (prefix+".apk")
    existing = set()
    refs = api(f"git/matching-refs/tags/{tag}")
    ref = next((r for r in refs if r["ref"] == "refs/tags/"+tag), None)
    if ref:
        if ref["object"]["sha"] != sha:
            sys.exit("Release tag points to a different commit")
        release = api(f"releases/tags/{tag}")
        existing = {a["name"] for a in release["assets"] if a["state"] == "uploaded"}
        if release["draft"] or release["prerelease"] or signed.name not in existing:
            sys.exit("Expected a published Android release before adding desktop files")
    else:
        next(ready_jobs(run_id, ["android"]))
        with download(run_id, "Android-signing-input", out, "CodexRemote-unsigned.apk") as unsigned:
            staged = unsigned.with_name(signed.name)
            sign(sha, unsigned, staged)
            install(staged, out)
        notes = f"""Android 手机安装 **{signed.name}**。桌面包分别上传，已有连接程序可以继续使用。

- Windows 64 位：Windows-x64
- Apple 芯片 Mac：macOS-arm64。应用采用本地签名，未公证。核对来源后，在「系统设置 → 隐私与安全性」中单独允许打开。
- 请勿分享配对二维码，也不要把连接端口开放到公网。

[安装与使用说明](https://github.com/{repo}/blob/{tag}/README.md) · [构建记录](https://github.com/{repo}/actions/runs/{run_id})"""
        subprocess.run(["gh", "release", "create", tag, "-R", repo, "--target", sha, "--title",
                        f"Codex 远程 {version}", "--notes", notes, signed], check=True)

    pending = {name for name in desktop if f"{prefix}-{name}.zip" not in existing}
    for target in ready_jobs(run_id, pending):
        with download(run_id, target, out, f"{prefix}-{target}.zip") as staged:
            with zipfile.ZipFile(staged) as z:
                if not z.getinfo(desktop[target]).file_size or z.testzip():
                    sys.exit(f"Invalid archive: {staged}")
            archive = install(staged, out)
        subprocess.run(["gh", "release", "upload", tag, "-R", repo, archive], check=True)
        print("Published", archive.name)


if __name__ == "__main__":
    if len(sys.argv) != 2 or not re.fullmatch("[0-9]+", sys.argv[1]):
        sys.exit("Usage: python ci/publish.py RUN_ID")
    publish(sys.argv[1])
