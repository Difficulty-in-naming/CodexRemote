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
    assert all(label.encode() in dex for label in ("最近", "按项目", "加载更多", "立即发送", "canSteer", "sendNow"))
    assert "正在思考".encode() in dex and "电脑端已排队".encode() not in dex
    assert b"Landroid/webkit/WebView;" in dex
    for screen in ["NativeUi", "Composer", "Transcript", "Markup", "Preferences", "Views$Sheet", "QuestionCard", "WebPage", "Relay", "Terminal"]:
        assert ("L"+package.replace(".", "/")+"/"+screen+";").encode() in dex
    for resource in ("res/anim/sheet_in.xml", "res/anim/sheet_out.xml", "res/drawable/ic_folder.xml",
                     "res/drawable/ic_fill.xml", "res/drawable/ic_term.xml", "assets/commonmark.txt"):
        assert resource in z.namelist(), resource
    assert b"Landroid/widget/SeekBar;" in dex and b"Landroid/widget/Switch;" in dex
    assert b"Landroid/widget/ViewAnimator;" in dex
    assert all(label.encode() in dex for label in ("聊天", "通知", "连接与更新", "从电脑检查更新", "从 GitHub 检查更新"))
print("Native APK:", version, "native chat, separate link viewer, no bundled HTML/JS assets")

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
    assert "android.webkit.WebView{" not in top and package+".WebPage{" not in top
    print("Foreground native conversation and input visible; no embedded webpage in the chat")
