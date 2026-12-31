"""Build and launch-test a native desktop distribution on the target OS."""
import platform
import plistlib
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from artifacts import install

src = Path(__file__).resolve().parents[1]
out = src.parent / "build"
out.mkdir(exist_ok=True)
name = "CodexRemote-Connect"
manifest = ET.parse(src/"android/AndroidManifest.xml").getroot()
version = manifest.attrib["{http://schemas.android.com/apk/res/android}versionName"]
if f'VERSION = "{version}"' not in (src/"host/server.py").read_text("utf8"):
    sys.exit("Desktop and Android versions differ")
mac = sys.platform == "darwin"
if mac and platform.machine() != "arm64":
    sys.exit("Build the Mac app on Apple Silicon with arm64 Python")
if not mac and sys.platform != "win32":
    sys.exit("Build on Windows or macOS")

def run(*args):
    subprocess.run(args, check=True, cwd=src)


with tempfile.TemporaryDirectory(dir=out) as tmp:
    stage = Path(tmp)
    dist = out if mac else stage
    options = ["--onedir", "--osx-bundle-identifier", "studio.minigames.codexremote.connect"] if mac else ["--onefile"]
    run(sys.executable, "-m", "PyInstaller", "--noconfirm", "--windowed", *options, "--noupx",
        "--name", name, "--log-level", "WARN", "--distpath", dist, "--specpath", stage, "--workpath", stage/"pkg",
        "--add-data", str(src/"host/GameView.cs")+":.",
        "--exclude-module", "numpy", "--exclude-module", "cv2",
        "--exclude-module", "matplotlib", src/"host/desktop.py")

    target = "macOS-arm64" if mac else "Windows-x64"
    archive = stage / f"CodexRemote-{version}-{target}.zip"
    if mac:
        app = dist / (name+".app")
        plist = app / "Contents/Info.plist"
        info = plistlib.loads(plist.read_bytes())
        info.update(CFBundleVersion=version, CFBundleShortVersionString=version,
                    NSLocalNetworkUsageDescription="允许已配对的移动设备通过局域网连接此 Mac 上的 Codex。")
        plist.write_bytes(plistlib.dumps(info))
        for doc in [src/"README.md", *(src/"licenses").iterdir(), *(src/"docs").glob("*.png")]:
            if not doc.name.startswith("pywin32"):
                target_doc = app/"Contents/Resources"/doc.relative_to(src)
                target_doc.parent.mkdir(exist_ok=True)
                target_doc.write_bytes(doc.read_bytes())
        exe = app/"Contents/MacOS"/name
        run("codesign", "--force", "--sign", "-", "--timestamp=none", app)
        run("codesign", "--verify", "--deep", "--strict", app)
        run("lipo", exe, "-verify_arch", "arm64")
        run("ditto", "-c", "-k", "--keepParent", app, archive)
    else:
        exe = dist / (name+".exe")
        with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED) as z:
            z.write(exe, exe.name)
            z.write(src/"README.md", "README.md")
            for doc in [*(src/"licenses").iterdir(), *(src/"docs").glob("*.png")]:
                z.write(doc, doc.relative_to(src))
    subprocess.run([exe, "--check"], check=True, timeout=45)
    install(archive, out, executable=None if mac else exe)
print(f"Verified startup, TLS identity and QR generation: {archive.name}")
