"""Check the preview APK and, with a device serial, its foreground Android conversation."""
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

root = Path(__file__).resolve().parent
manifest = ET.parse(root/"android/AndroidManifest.xml").getroot()
version = manifest.attrib["{http://schemas.android.com/apk/res/android}versionName"]
package = manifest.attrib["package"]
apk = root.parent/"build"/f"CodexRemote-{version}-preview.apk"
with ZipFile(apk) as z:
    assert not any(p.endswith((".html", ".js", ".css")) for p in z.namelist())
    dex = b"".join(z.read(p) for p in z.namelist() if p.endswith(".dex"))
    assert b"Landroid/webkit/" not in dex
    for screen in ["NativeUi", "Composer", "Transcript", "Markup", "Preferences", "Views$Sheet"]:
        assert ("L"+package.replace(".", "/")+"/"+screen+";").encode() in dex
    for resource in ("res/anim/sheet_in.xml", "res/anim/sheet_out.xml", "res/drawable/ic_folder.xml",
                     "res/drawable/ic_fill.xml", "assets/commonmark.txt"):
        assert resource in z.namelist(), resource
    assert b"Landroid/widget/SeekBar;" in dex and b"Landroid/widget/Switch;" in dex
print("Native APK:", version, "no web runtime or HTML/JS assets")

if len(sys.argv) == 2:
    def shell(*args):
        return subprocess.check_output(["adb", "-s", sys.argv[1], "shell", *args],
                                       encoding="utf8", errors="replace", timeout=15)

    app = package + ".preview"
    assert "versionName="+version in shell("dumpsys","package",app)
    top = shell("dumpsys", "activity", "top")
    assert app+"/"+package+".Main" in top
    for name in [package+".NativeUi", package+".Composer", "android.widget.EditText", "android.widget.ScrollView"]:
        assert re.search(re.escape(name)+r"\{\w+ V", top), name+" is not visible; open a chat in the preview app"
    assert "com.android.webview:sandboxed" not in shell("dumpsys","activity","services",app)
    print("Foreground native conversation and input visible; no WebView renderer")
