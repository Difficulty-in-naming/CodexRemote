"""Sign the production APK on a trusted machine outside public Actions runners."""
import json
import os
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path
from artifacts import install


tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
profile = Path(os.environ["ANDROID_SIGNING_PROFILE"])
manifest = ET.parse("android/AndroidManifest.xml").getroot()
android = "{http://schemas.android.com/apk/res/android}"
version = manifest.attrib[android + "versionName"]
code = manifest.attrib[android + "versionCode"]
if not re.fullmatch(r"\d+\.\d+\.\d+", version) or not code.isdecimal():
    raise SystemExit("Invalid Android release version")
unsigned = Path("../build/CodexRemote-unsigned.apk")


def check_package(apk):
    info = subprocess.check_output([tools/"aapt", "dump", "badging", apk], text=True)
    expected = f"package: name='studio.minigames.codexremote' versionCode='{code}' versionName='{version}'"
    if not info.startswith(expected) or "application-debuggable" in info or "application-testOnly" in info:
        raise SystemExit("Unexpected package, version or build configuration")
    subprocess.run([tools/"zipalign", "-c", "4", apk], check=True)


check_package(unsigned)
config = json.loads(profile.read_text())
signer = tools / "apksigner"
with tempfile.TemporaryDirectory(dir=unsigned.parent) as tmp:
    signed = Path(tmp) / f"CodexRemote-{version}.apk"
    subprocess.run([signer, "sign", "--ks", config["keystorePath"], "--ks-key-alias", config["keyAlias"],
                    "--ks-pass", "stdin", "--key-pass", "stdin", "--v4-signing-enabled", "false",
                    "--out", signed, unsigned], check=True, text=True,
                   input=config["storePassword"]+"\n"+config["keyPassword"]+"\n")
    check_package(signed)
    report = subprocess.check_output([signer, "verify", "--verbose", "--print-certs", signed], text=True)
    fingerprints = re.findall(r"Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]+)", report)
    if fingerprints != [config["certificateSha256"].replace(":", "").lower()] or "Android Debug" in report:
        raise SystemExit("Unexpected signing certificate")
    install(signed, unsigned.parent)
print(f"Release {version} ({code}): signing identity, APK signature and alignment verified")
