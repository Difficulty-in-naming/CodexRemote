"""Check shared native UI contracts, the preview APK and optionally its foreground conversation."""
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
    ios = root/"ios/CodexRemote"
    swift = "\n".join(path.read_text(encoding="utf-8") for path in ios.glob("*.swift"))
    for label in ("最近", "按项目", "加载更多", "正在加载聊天…", "发送中…", "已发送", "本轮改动", "正在思考", "立即发送",
                  "回到最新消息", "显示更多", "复制表格", "展开表格", "复制代码", "启用自动换行", "停用自动换行",
                  "已检查的图像", "已查看", "差异编辑", "此智能体修改了", "上下文已自动压缩", "推理强度已从",
                  "summary", "gallery", "threads", "segments", "answered", "headline", "recent", "inlineMedia",
                  "canSteer", "sendNow", "directSteer", "startQueued",
                  "有问题待回答", "全部跳过", "answers", "questionNotice", "mobileStarted", "远程终端", "连接与更新",
                  "正在检查 Unity…", "显示工具栏", "收起工具栏", "截图标注", "撤销", "放入草稿",
                  "暂存继续", "暂存", "这里想怎么改？", "轻点放标签，点标签写说明，拖动涂鸦",
                  "恢复默认", "下一步预测", "复制深度链接", "填入预测，不发送", "从 GitHub 检查更新",
                  "切换电脑", "添加电脑", "移除当前电脑", "relayFirst", "云中继", "CR2", "P2P 直连", "/p2p/phone", "tcp1"):
        assert label.encode() in dex and label in swift, label
    java = (root/"android/java/NativeUi.java").read_text(encoding="utf-8")
    assert re.search(r"PAGE_SIZE\s*=\s*20\b", java) and re.search(r"pageSize\s*=\s*20\b", swift)
    assert re.search(r'"questions"\s*:\s*true', (ios/"Connection.swift").read_text(encoding="utf-8"))
    assert 'case "questions"' in swift and 'send("answer"' in swift
    assert "UIDocumentPickerViewController" in swift and "SFSafariViewController" in swift
    assert "正在思考".encode() in dex and "电脑端已排队".encode() not in dex
    assert b"Landroid/webkit/WebView;" in dex
    for screen in ["NativeUi", "Composer", "PlayNotes", "Transcript", "Markup", "Preferences", "Views$Sheet", "QuestionCard", "WebPage", "Relay", "Terminal"]:
        assert ("L"+package.replace(".", "/")+"/"+screen+";").encode() in dex
    for resource in ("res/anim/sheet_in.xml", "res/anim/sheet_out.xml", "res/drawable/ic_folder.xml",
                     "res/drawable/ic_fill.xml", "res/drawable/ic_term.xml", "res/drawable/ic_split.xml",
                     "res/drawable/ic_images.xml", "res/drawable/ic_expand.xml", "res/drawable/ic_wrap.xml",
                     "res/drawable/ic_chat.xml", "res/drawable/ic_pen.xml", "res/drawable/ic_cube.xml",
                     "res/drawable/ic_compress.xml", "res/drawable/ic_braces.xml", "assets/commonmark.txt"):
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
