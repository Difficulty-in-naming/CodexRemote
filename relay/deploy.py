"""Deploy a private relay. Never upload the pairing identity."""
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
WRANGLER = "wrangler@4.177.0"


def wrangler(*args):
    npx = shutil.which("npx.cmd" if os.name == "nt" else "npx")
    if not npx:
        sys.exit("请先安装带 npx 的 Node.js。")
    result = subprocess.run([npx, "--yes", WRANGLER, *args], cwd=HERE, capture_output=True,
                            encoding="utf8", errors="replace", stdin=subprocess.DEVNULL,
                            env={**os.environ, "NO_COLOR": "1", "WRANGLER_SEND_METRICS": "false",
                                 "WRANGLER_HIDE_BANNER": "true"})
    if result.returncode and not (args == ("whoami", "--json") and result.stdout.strip()):
        sys.exit(result.stderr.strip() or "Wrangler 执行失败，请检查登录和 Workers 权限。")
    return result.stdout


def deploy(store):
    if not json.loads(wrangler("whoami", "--json")).get("loggedIn"):
        sys.exit(f"请先运行 npx {WRANGLER} login，在浏览器授权后再运行此脚本。")
    path = store / "relay.json"
    store.mkdir(mode=0o700, parents=True, exist_ok=True)
    if os.name == "nt":
        import win32crypt
    if path.exists():
        raw = path.read_bytes()
        if os.name == "nt":
            raw = win32crypt.CryptUnprotectData(raw, None, None, None, 0)[1]
        config = json.loads(raw)
        name = config["url"].split("//")[-1].split(".")[0]
        key = config["key"]
        if not re.fullmatch(r"codexremote-[0-9a-f]{16}", name) or not re.fullmatch(r"[0-9a-f]{64}", key):
            sys.exit("已有自定义配置，未覆盖。")
    else:
        name = "codexremote-" + secrets.token_hex(8)
        key = secrets.token_hex(32)
    with tempfile.TemporaryDirectory(dir=store) as folder:
        secret = Path(folder) / "secrets.json"
        secret.write_text(json.dumps({"HOST_KEY": key}), encoding="utf8")
        result = wrangler("deploy", "--name", name, "--keep-vars", "--secrets-file", str(secret))
        match = re.search(r"https://(" + name + r"\.[a-zA-Z0-9-]+\.workers\.dev)\b", result)
        if not match:
            sys.exit("未能确认 workers.dev 地址，请检查 Cloudflare 的 Workers 子域设置。原配置未更改。")
        url = "wss://" + match[1]
        if path.exists() and config["url"] != url:
            sys.exit("部署账户与原中继不一致，未更改本机配置。")
        raw = json.dumps({"url": url, "key": key}).encode()
        if os.name == "nt":
            raw = win32crypt.CryptProtectData(raw, "Codex Remote Relay", None, None, None, 0)
        with tempfile.NamedTemporaryFile(dir=folder, delete=False) as out:
            out.write(raw)
        os.replace(out.name, path)
    print("已部署。请重启电脑连接程序，看到「云中继就绪」后让手机在同一局域网连接一次。")


if __name__ == "__main__":
    base = Path(os.environ["LOCALAPPDATA"]) if os.name == "nt" else Path.home() / "Library/Application Support"
    deploy(base / "CodexRemote")
