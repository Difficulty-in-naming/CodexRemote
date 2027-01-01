import asyncio
import base64
import datetime as dt
import errno
import ipaddress
import os
import plistlib
import queue
import re
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import tkinter as tk
import webbrowser
from updates import DesktopUpdate, check_desktop, RELEASE_PAGE
from pathlib import Path
from tkinter import messagebox, ttk

import qrcode
import relay
from websockets.exceptions import WebSocketException
if os.name == "nt":
    import win32con
    import win32crypt
    import win32gui
    import winreg
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from server import Bridge, VERSION, linked_session

PORT = 47653
USB_PORT = 47655
WINDOW_TITLE = f"Codex 远程 · {VERSION}"


def login_start(enabled=None):
    args = [sys.executable]
    if not getattr(sys, "frozen", False):
        args.append(str(Path(__file__).resolve()))
    args.append("--autostart")
    if os.name == "nt":
        command = subprocess.list2cmdline(args)
        key = r"Software\Microsoft\Windows\CurrentVersion\Run"
        rights = winreg.KEY_QUERY_VALUE | (winreg.KEY_SET_VALUE if enabled is not None else 0)
        try:
            open_key = winreg.CreateKeyEx if enabled else winreg.OpenKey
            with open_key(winreg.HKEY_CURRENT_USER, key, 0, rights) as run:
                if enabled:
                    winreg.SetValueEx(run, "CodexRemote", 0, winreg.REG_SZ, command)
                elif enabled is False:
                    winreg.DeleteValue(run, "CodexRemote")
                return winreg.QueryValueEx(run, "CodexRemote")[0] == command
        except FileNotFoundError:
            if enabled:
                raise
            return False
    label = "studio.minigames.codexremote.connect"
    path = Path.home() / "Library/LaunchAgents" / (label + ".plist")
    if enabled:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(plistlib.dumps(dict(Label=label, ProgramArguments=args, RunAtLoad=True)))
    elif enabled is False:
        path.unlink(missing_ok=True)
    return path.exists() and plistlib.loads(path.read_bytes()).get("ProgramArguments") == args


def usb_route(adb):
    def run(*args):
        return subprocess.check_output([adb, "-d", *args], stderr=subprocess.DEVNULL, timeout=4,
                                       creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)

    endpoint = f"tcp:{USB_PORT}"
    try:
        for line in run("reverse", "--list").decode().splitlines():
            fields = line.split()
            if len(fields) >= 2 and fields[-2] == endpoint:
                return "USB 直连就绪" if fields[-1] == endpoint else "USB 端口已占用"
        apps = run("shell", "pm", "list", "packages", "studio.minigames.codexremote").splitlines()
        if not {b"package:studio.minigames.codexremote", b"package:studio.minigames.codexremote.preview"}.intersection(apps):
            return "USB · 请安装安卓客户端"
        run("reverse", "--no-rebind", endpoint, endpoint)
        return "USB 直连就绪"
    except (OSError, subprocess.SubprocessError):
        return "USB · 等待一台已授权调试的手机"


def desktop_app():
    if sys.platform == "darwin":
        for folder in (Path("/Applications"), Path.home() / "Applications"):
            app = folder / "Codex.app/Contents/MacOS"
            for name in ("Codex", "ChatGPT"):
                if (app / name).is_file():
                    return app / name
    elif os.name == "nt":
        # Use the package's own App Execution Alias, not the protected WindowsApps executable.
        folder = Path(os.environ["LOCALAPPDATA"]) / "Microsoft/WindowsApps/OpenAI.Codex_2p2nqsd0c76g0"
        for name in ("chatgpt-desktop.exe", "codex-desktop.exe"):
            if (folder / name).is_file():
                return folder / name
    raise ValueError("未找到 Codex 桌面应用。")


def identity(directory):
    directory.mkdir(mode=0o700, exist_ok=True, parents=True)
    path = directory / "pairing.bin"
    if not path.exists():
        key = ec.generate_private_key(ec.SECP256R1())
        now = dt.datetime.now(dt.timezone.utc)
        name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, "Codex Remote")])
        cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                .public_key(key.public_key()).serial_number(x509.random_serial_number())
                .not_valid_before(now - dt.timedelta(days=1)).not_valid_after(now + dt.timedelta(days=1825))
                .sign(key, hashes.SHA256()))
        pem = cert.public_bytes(serialization.Encoding.PEM)
        pem += key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8,
                                 serialization.NoEncryption())
        data = secrets.token_urlsafe(32).encode() + b"\n" + pem
        if os.name == "nt":
            data = win32crypt.CryptProtectData(data, "Codex Remote", None, None, None, 0)
        with open(path, "xb", opener=lambda p, flags: os.open(p, flags, 0o600)) as out:
            out.write(data)
    raw = path.read_bytes()
    if os.name == "nt":
        raw = win32crypt.CryptUnprotectData(raw, None, None, None, 0)[1]
    token, pem = raw.split(b"\n", 1)
    cert = x509.load_pem_x509_certificate(pem)
    pin = base64.urlsafe_b64encode(cert.fingerprint(hashes.SHA256())).decode().rstrip("=")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        f = Path(tmp) / "local.pem"
        f.write_bytes(pem)
        context.load_cert_chain(f)
    return context, pin, token.decode()


def addresses():
    private = [ipaddress.ip_network(s) for s in ("192.168.0.0/16","10.0.0.0/8","172.16.0.0/12","100.64.0.0/10")]
    if sys.platform == "darwin":
        interfaces = subprocess.check_output(["/sbin/ifconfig", "-a"], text=True)
        ips = re.findall(r"^\s+inet ([0-9.]+) ", interfaces, re.M)
    else:
        ips = socket.gethostbyname_ex(socket.gethostname())[2]
        # Some VPN adapters register only an interface address, not a hostname.
        if os.name == "nt":
            interfaces = subprocess.check_output([str(Path(os.environ["SystemRoot"])/"System32/ipconfig.exe")],
                                                 creationflags=subprocess.CREATE_NO_WINDOW)
            ips.extend(v.decode() for v in re.findall(rb"IPv4[^\r\n:]*:\s*(\d+\.\d+\.\d+\.\d+)", interfaces))
    return list(dict.fromkeys(ip for ip in ips
                             if any(ipaddress.ip_address(ip) in net for net in private)))


class Window:
    def __init__(self, root):
        self.root = root
        self.messages = queue.Queue()
        self.bridge = None
        self.loop = asyncio.new_event_loop()
        base = Path(os.environ["LOCALAPPDATA"]) if os.name == "nt" else Path.home() / "Library/Application Support"
        self.store = base / "CodexRemote"
        self.home = Path(os.environ.get("CODEX_HOME", Path.home() / ".codex"))
        self.ctx, self.pin, self.token = identity(self.store)
        self.adb = shutil.which("adb")
        self.usb_task = None
        ips = addresses()
        if not ips and (self.adb or relay.bundled_profile() or (self.store / "relay.json").exists()):
            ips = ["127.0.0.1"]
        if not ips:
            raise ValueError("请先连接局域网或私人 VPN，再打开连接程序。")
        root.title(WINDOW_TITLE)
        root.configure(bg="#141414")
        root.resizable(False, False)
        def label(text, size, color="#ffffff"):
            font = ("PingFang SC", size+3) if sys.platform == "darwin" else ("Microsoft YaHei UI", size)
            t = tk.Label(root, text=text, font=font, fg=color, bg="#141414")
            t.pack(padx=25, pady=3)
            return t
        label("", 4)
        label("连接手机", 17)
        self.scan_hint = label("正在准备配对码…", 10, "#bbbbbb")
        self.ip = ttk.Combobox(root, values=ips, state="readonly", justify="center", width=29)
        self.address_file = self.store / "address.txt"
        last = self.address_file.read_text().strip() if self.address_file.exists() else None
        self.ip.set(last if last in ips else ips[0])
        self.ip.pack(pady=12)
        self.ip.bind("<<ComboboxSelected>>", lambda _: self.run())
        extra = tk.Frame(root, bg="#141414")
        extra.pack(pady=(0,12))
        tk.Label(extra, text="同时监听", fg="#bbbbbb", bg="#141414").pack(side="left", padx=6)
        self.extra_file = self.store / "extra-address.txt"
        self.extra = ttk.Combobox(extra, values=["关闭", *ips], state="readonly", width=19)
        saved = self.extra_file.read_text().strip() if self.extra_file.exists() else ""
        self.extra.set(saved if saved in ips and saved != self.ip.get() else "关闭")
        self.extra.pack(side="left")
        self.extra.bind("<<ComboboxSelected>>", lambda _: self.listen_extra())
        self.relay_task = None
        self.usb_status = label("正在检查 USB…" if self.adb else "USB 直连需安装 ADB", 9, "#bbbbbb")
        self.relay_status = label("云中继未配置", 9, "#bbbbbb")
        self.secondary = None
        self.request = None
        self.qr = tk.Label(root, bd=0, bg="white")
        self.qr.pack()
        self.legacy = tk.BooleanVar()
        self.compatibility = tk.Checkbutton(root, text="旧版手机配对码（仅直连）", variable=self.legacy,
                                            command=self.show_code, bg="#141414", fg="white",
                                            activebackground="#141414", activeforeground="white",
                                            selectcolor="#303030")
        self.status = label("准备连接…", 11, "#86d9ae")
        label("手机发起的任务使用完全访问，请勿分享配对码", 10, "#bbbbbb")
        self.terminal_status = label("手机终端已关闭", 10, "#bbbbbb")
        options = tk.Frame(root, bg="#141414")
        options.pack(pady=(6,0))
        self.link_button = ttk.Button(options, text="联动打开 Codex", state="disabled", command=self.open_desktop)
        self.link_button.pack(side="left", padx=10)
        self.autostart = tk.BooleanVar()
        toggle = tk.Checkbutton(options, text="开机自启", variable=self.autostart, command=self.toggle_startup,
                                bg="#141414", fg="white", activebackground="#141414", activeforeground="white",
                                selectcolor="#303030")
        toggle.pack(side="left", padx=10)
        try:
            self.autostart.set(login_start())
        except (OSError, plistlib.InvalidFileException):
            toggle.configure(state="disabled", text="无法读取启动项")
        self.pending_update = None
        self.live = None
        exe = Path(sys.executable)
        program = exe.parents[2] if sys.platform == "darwin" else exe
        if getattr(sys, "frozen", False) and program.suffix.lower() in (".app", ".exe"):
            self.live = program
            self.original = self.live.stat()
            self.update_off = self.store / "auto-update.off"
            self.auto_update = tk.BooleanVar(value=not self.update_off.exists())
            tk.Checkbutton(options, text="自动更新", variable=self.auto_update, command=self.toggle_updates,
                           bg="#141414", fg="white", activebackground="#141414", activeforeground="white",
                           selectcolor="#303030").pack(side="left", padx=10)
            root.after(5000, self.scheduled_update)
        buttons = tk.Frame(root, bg="#141414")
        buttons.pack(pady=(10,20))
        self.copy_button = ttk.Button(buttons, text="复制配对码", command=self.copy)
        self.reset_button = ttk.Button(buttons, text="撤销配对", command=self.reset)
        self.update_button = ttk.Button(buttons, text="检查更新", command=self.check_update)
        self.terminal_button = ttk.Button(buttons, text="授权终端", state="disabled", command=self.toggle_terminal)
        for button in (self.copy_button, self.reset_button, self.terminal_button, self.update_button):
            button.pack(side="left", padx=6)
        root.protocol("WM_DELETE_WINDOW", self.close)
        if sys.platform == "darwin":
            root.createcommand("tk::mac::Quit", self.close)
        self.worker = threading.Thread(target=self.serve, daemon=True)
        self.worker.start()
        if "--handover" in sys.argv:
            self.ip.configure(state="disabled")
            self.extra.configure(state="disabled")
            self.copy_button.configure(state="disabled")
            self.reset_button.configure(state="disabled")
            self.qr.configure(text="新版接管中 · 旧任务结束后请关闭旧窗口", bg="#141414", fg="#bbbbbb")
            asyncio.run_coroutine_threadsafe(self.bind(self.ip.get(), True), self.loop)
        else:
            self.run()
        self.poll()

    def toggle_startup(self):
        enabled = self.autostart.get()
        try:
            self.autostart.set(login_start(enabled))
        except OSError as exc:
            self.autostart.set(not enabled)
            messagebox.showerror("开机自启", f"无法修改当前用户的登录启动项：{exc}", parent=self.root)

    def open_desktop(self):
        if not messagebox.askokcancel("联动打开 Codex",
                "联动后，手机可以立即补充正在执行的完全访问任务。\n\n"
                "请先等现有任务完成并完全退出 Codex，再点确定。联动期间请保持连接程序打开。",
                parent=self.root):
            return
        self.link_button.configure(state="disabled", text="正在打开 Codex…")
        asyncio.run_coroutine_threadsafe(self.link(), self.loop)

    async def link(self):
        try:
            app = desktop_app()

            def launch(url):
                subprocess.Popen([app], env=dict(os.environ, CODEX_APP_SERVER_WS_URL=url))

            await linked_session(self.bridge.codex, launch, lambda text: self.messages.put(("link", text)))
        except TimeoutError:
            self.messages.put("未能联动。请完全退出 Codex 后再打开。")
        except (ValueError, OSError, subprocess.SubprocessError, WebSocketException):
            self.messages.put("无法联动，请检查 Codex 桌面应用和 CLI。")
        finally:
            self.messages.put(("link", None))

    async def usb(self):
        try:
            server = await self.listen("127.0.0.1", USB_PORT)
        except OSError:
            self.messages.put(("usb", "USB 端口已占用"))
            return
        try:
            previous = None
            while True:
                status = await asyncio.to_thread(usb_route, self.adb)
                if status != previous:
                    self.messages.put(("usb", status))
                    previous = status
                await asyncio.sleep(4)
        finally:
            server.close()
            server.close_clients()
            await server.wait_closed()

    async def start_relay(self, ip):
        self.bridge.punch = None
        if self.relay_task:
            self.relay_task.cancel()
            await asyncio.gather(self.relay_task, return_exceptions=True)
            self.relay_task = None
        self.bridge.routes = {"direct": [ip]}
        def status(text):
            self.messages.put(("relay", text))
        try:
            self.bridge.routes, link = relay.routes(ip, self.store, self.bridge, self.ctx, status)
            if not link:
                status("云中继未配置")
                return
            if self.bridge.routes.get("p2p"):
                self.bridge.punch = link.punch
            self.relay_task = asyncio.create_task(link.run())
        except Exception:
            status("云中继配置不可用，请重新部署")

    def ask_pair(self, ip, code, decision):
        if decision.done():
            return
        prompt = tk.Toplevel(self.root)
        self.request = (decision, prompt)
        prompt.title("手机请求配对")
        prompt.transient(self.root)
        prompt.resizable(False, False)
        prompt.configure(bg="#141414")

        def decide(allow):
            def respond():
                if not decision.done():
                    decision.set_result(allow)
            self.loop.call_soon_threadsafe(respond)
            prompt.destroy()
            self.request = None

        prompt.protocol("WM_DELETE_WINDOW", lambda: decide(False))
        prompt.bind("<Escape>", lambda _: decide(False))
        tk.Label(prompt, text=f"来自 {ip} 的连接请求", bg="#141414", fg="white").pack(pady=(20,6))
        tk.Label(prompt, text="  ".join(code[i:i+4] for i in range(0,12,4)),
                 bg="#141414", fg="#86d9ae", font=("Courier", 21, "bold")).pack(padx=24, pady=8)
        tk.Label(prompt, text="请在 60 秒内确认两端核对码完全一致。\n配对后，手机可查看聊天、批准操作，\n并以完全访问权限发起任务，读写电脑文件和联网。",
                 bg="#141414", fg="#dddddd").pack(padx=18, pady=6)
        buttons = tk.Frame(prompt, bg="#141414")
        buttons.pack(pady=(8,20))
        deny = ttk.Button(buttons, text="拒绝", command=lambda: decide(False))
        deny.pack(side="left", padx=6)
        deny.focus_set()
        ttk.Button(buttons, text="一致，同意配对", command=lambda: decide(True)).pack(side="left", padx=6)
        prompt.bell()

    def toggle_terminal(self):
        terminal = self.bridge.terminal
        if self.terminal_button.cget("text") != "授权终端":
            self.loop.call_soon_threadsafe(terminal.revoke)
            return
        if messagebox.askyesno(
                "授权手机终端", "输入一次性授权码的手机将可以用当前电脑账户直接运行命令，包括 SSH。"
                "\n此权限独立于聊天审批，直到关闭终端权限或退出连接程序。\n\n要生成授权码吗？",
                parent=self.root, default="no"):
            self.loop.call_soon_threadsafe(terminal.issue)

    def toggle_updates(self):
        enabled = self.auto_update.get()
        try:
            if enabled:
                self.update_off.unlink(missing_ok=True)
                self.check_update(automatic=True)
            else:
                self.update_off.touch()
        except OSError as exc:
            self.auto_update.set(not enabled)
            messagebox.showerror("自动更新", f"无法保存更新设置：{exc}", parent=self.root)

    def scheduled_update(self):
        if self.auto_update.get():
            self.check_update(automatic=True)
        self.root.after(6 * 60 * 60 * 1000, self.scheduled_update)

    def check_update(self, automatic=False):
        if self.update_button.instate(["disabled"]):
            return
        if self.pending_update:
            if not automatic:
                self.close(restart=True)
            return
        self.update_button.configure(text="检查中…", state="disabled")

        def check():
            try:
                version, result = check_desktop(VERSION)
                if result and self.live:
                    self.messages.put(("downloading",))
                    result = DesktopUpdate(version, result)
            except ValueError as exc:
                version, result = None, str(exc)
            except Exception:
                version, result = None, "下载或验证新版失败。请检查网络和安装目录写入权限。"
            self.messages.put(("update", version, result, automatic))
        threading.Thread(target=check, daemon=True).start()

    def show_update(self, version, result, automatic):
        self.update_button.configure(text="检查更新", state="normal")
        if isinstance(result, DesktopUpdate):
            self.pending_update = result
            self.update_button.configure(text="重启更新")
            if not automatic:
                self.root.after_idle(self.check_update)
        elif automatic:
            return
        elif not version:
            if messagebox.askyesno("检查更新", result+"\n打开 GitHub 发布页？", parent=self.root):
                webbrowser.open(RELEASE_PAGE)
        elif result:
            if messagebox.askyesno("发现新版本", f"当前版本 {VERSION}，可更新至 {version}。\n"
                                   "要下载适合这台电脑的安装包吗？请等任务结束后再替换连接程序。", parent=self.root):
                if not webbrowser.open(result):
                    messagebox.showerror("无法开始下载", "请使用浏览器打开 GitHub 发布页。", parent=self.root)
        else:
            messagebox.showinfo("检查更新", f"没有可用更新。当前版本 {VERSION}，GitHub 正式版 {version}。", parent=self.root)

    def copy(self):
        self.root.clipboard_clear()
        self.root.clipboard_append(self.code)
        self.status.configure(text="已复制，请妥善保管配对码")

    def reset(self):
        if messagebox.askyesno("撤销配对", "已配对的手机将断开，需要重新扫码。继续吗？"):
            (self.store / "pairing.bin").unlink()
            self.ctx, self.pin, self.token = identity(self.store)
            self.run()

    def run(self):
        self.ip.configure(state="disabled")
        self.extra.configure(state="disabled")
        self.copy_button.configure(state="disabled")
        self.compatibility.pack_forget()
        self.scan_hint.configure(text="正在准备配对码…")
        self.qr.configure(image="")
        self.status.configure(text="准备连接…")
        asyncio.run_coroutine_threadsafe(self.bind(self.ip.get()), self.loop)

    def listen_extra(self):
        ip = self.extra.get()
        if ip == self.ip.get():
            self.extra.set("关闭")
            ip = "关闭"
        self.extra.configure(state="disabled")
        asyncio.run_coroutine_threadsafe(self.bind_extra(ip), self.loop)

    async def listen(self, ip, port):
        return await asyncio.start_server(self.bridge.accept, ip, port, ssl=self.ctx,
                                          ssl_handshake_timeout=6, limit=128*1024)

    async def stop_extra(self):
        if self.secondary:
            self.secondary.close()
            self.secondary.close_clients()
            await self.secondary.wait_closed()
            self.secondary = None

    async def bind_extra(self, ip):
        try:
            await self.stop_extra()
            if ip != "关闭":
                self.secondary = await self.listen(ip, PORT)
                self.secondary_ip = ip
            self.extra_file.write_text(ip if self.secondary else "")
            self.messages.put(("extra", None))
        except OSError as err:
            self.messages.put(("extra", str(err)[:90]))
        finally:
            main = self.listener.sockets[0].getsockname()[0]
            self.bridge.routes = dict(self.bridge.routes, direct=[main, ip] if self.secondary else [main])

    def show_code(self):
        ip = self.ip.get()
        routes = self.bridge.routes
        # First contact needs the relay address even when later connections prefer direct.
        if routes.get("url") and not self.legacy.get():
            host = routes["url"].removeprefix("wss://")
            self.code = f"CR2:{ip}:{PORT}:{self.pin}:{self.token}:{host}:{routes['ticket']}"
            self.scan_hint.configure(text="跨网二维码 · 云中继就绪后可用移动数据扫码")
        else:
            self.code = f"CR1:{ip}:{PORT}:{self.pin}:{self.token}"
            self.scan_hint.configure(text="直连二维码 · 需同一局域网、私人 VPN 或 USB")
        qr = qrcode.QRCode(border=4)
        qr.add_data(self.code)
        matrix = qr.get_matrix()
        size = len(matrix)
        pic = tk.PhotoImage(width=size, height=size)
        pic.put(" ".join("{"+" ".join("#000000" if b else "#ffffff" for b in row)+"}" for row in matrix))
        self.image = pic.zoom(max(4, 305 // size))
        self.qr.configure(image=self.image)

    async def bind(self, ip, handover=False):
        try:
            if self.bridge is None:
                self.bridge = Bridge(self.home, self.token, self.messages.put)
                self.listener = None
            if self.usb_task:
                self.usb_task.cancel()
                await asyncio.gather(self.usb_task, return_exceptions=True)
                self.usb_task = None
            if self.bridge.token != self.token:
                self.bridge.terminal.revoke()
            self.bridge.token = self.token
            self.bridge.pin = self.pin
            if self.listener:
                self.listener.close()
                self.listener.close_clients()
                for w in list(self.bridge.connected):
                    w.close()
                await self.stop_extra()
                await self.listener.wait_closed()
            if handover:
                pairing = self.store / "pairing.bin"
                stamp = pairing.stat().st_mtime_ns
                self.listener = await self.listen(ip, PORT+1)
                self.messages.put("新版已就绪，等待手机连接")
                while True:
                    await asyncio.sleep(2)
                    if not pairing.exists() or pairing.stat().st_mtime_ns != stamp:
                        self.bridge.terminal.revoke()
                        self.listener.close()
                        self.listener.close_clients()
                        for w in list(self.bridge.connected):
                            w.close()
                        raise ValueError("旧窗口已撤销配对，请重启新版连接程序。")
                    try:
                        main = await self.listen(ip, PORT)
                    except OSError as exc:
                        if exc.errno in (errno.EADDRINUSE, 10048):
                            continue
                        raise
                    # Retire just the temporary listener, keeping active sessions intact.
                    self.listener.close()
                    self.listener = main
                    break
            else:
                self.listener = await self.listen(ip, PORT)
            if self.adb:
                self.usb_task = asyncio.create_task(self.usb())
            await self.start_relay(ip)
            self.address_file.write_text(ip)
            self.messages.put(None)
            if not self.bridge.connected:
                self.messages.put("等待手机连接")
        except Exception as err:
            self.messages.put(("bind_failed",))
            self.messages.put(str(err)[:80])

    def poll(self):
        while not self.messages.empty():
            message = self.messages.get()
            if isinstance(message, tuple):
                if message[0] == "terminal":
                    value = message[1]
                    if value == "enabled":
                        self.terminal_status.configure(text="已授权一台手机运行命令", fg="#ffd083")
                        self.terminal_button.configure(text="关闭终端")
                    elif value:
                        self.terminal_status.configure(text=f"终端授权码  {value[:4]} {value[4:]}  ·  2 分钟内有效", fg="#ffd083")
                        self.terminal_button.configure(text="取消授权")
                    else:
                        self.terminal_status.configure(text="手机终端已关闭", fg="#bbbbbb")
                        self.terminal_button.configure(text="授权终端")
                elif message[0] == "usb":
                    self.usb_status.configure(text=message[1])
                elif message[0] == "relay":
                    self.relay_status.configure(text=message[1])
                elif message[0] == "link":
                    self.link_button.configure(text=message[1] or "联动打开 Codex",
                                               state="disabled" if message[1] else "normal")
                elif message[0] == "update":
                    self.show_update(*message[1:])
                elif message[0] == "downloading":
                    self.update_button.configure(text="下载中…")
                elif message[0] == "pair":
                    self.ask_pair(*message[1:])
                elif message[0] == "dismiss" and self.request and self.request[0] is message[1]:
                    self.request[1].destroy()
                    self.request = None
                elif message[0] == "bind_failed":
                    self.ip.configure(state="readonly")
                elif message[0] == "extra":
                    self.extra.configure(state="readonly")
                    if message[1]:
                        self.extra.set("关闭")
                        self.status.configure(text="第二个地址无法监听："+message[1], wraplength=320)
            elif message is None:
                self.ip.configure(state="readonly")
                self.copy_button.configure(state="normal")
                self.reset_button.configure(state="normal")
                self.terminal_button.configure(state="normal")
                if self.link_button.cget("text") == "联动打开 Codex":
                    self.link_button.configure(state="normal")
                if self.bridge.routes.get("url"):
                    self.compatibility.pack(before=self.status)
                self.show_code()
                if self.extra.get() != "关闭":
                    self.listen_extra()
                else:
                    self.extra.configure(state="readonly")
            else:
                self.status.configure(text=message, wraplength=320)
        self.root.after(300, self.poll)

    def serve(self):
        # Let cancelled terminal tasks reap their child processes before the event loop exits.
        with asyncio.Runner(loop_factory=lambda: self.loop) as runner:
            self.loop.run_forever()
            if self.bridge:
                self.bridge.terminal.revoke()
                for server in (self.listener, self.secondary):
                    if server:
                        server.close()
                        server.abort_clients()
                if self.usb_task:
                    self.usb_task.cancel()
                if self.relay_task:
                    self.relay_task.cancel()
                runner.run(self.bridge.codex.close())

    def close(self, restart=False):
        if restart and not messagebox.askokcancel("重启更新",
                f"已验证 {self.pending_update.version}，现在重启连接程序？手机会短暂断开。", parent=self.root):
            return
        if self.bridge and self.bridge.codex.desktop:
            messagebox.showinfo("桌面已联动", "请先等任务完成并退出联动的 Codex，再关闭连接程序。", parent=self.root)
            return
        if self.bridge and (self.bridge.codex.running or self.bridge.terminal.writer):
            if restart:
                messagebox.showinfo("稍后更新", "请等手机任务完成、关闭手机终端后再重启。", parent=self.root)
                return
            if not messagebox.askokcancel("关闭连接", "还有手机发起的任务在执行，退出可能中断任务。仍要退出吗？"):
                return
        if self.pending_update and (restart or self.auto_update.get()):
            try:
                self.pending_update.install(self.live, self.original)
            except (OSError, ValueError) as exc:
                messagebox.showerror("未能安装更新", f"请重新打开连接程序后再试。\n{exc}", parent=self.root)
                if restart:
                    return
        self.loop.call_soon_threadsafe(self.loop.stop)
        self.worker.join(timeout=3)
        if restart:
            try:
                subprocess.Popen([sys.executable], env=dict(os.environ, PYINSTALLER_RESET_ENVIRONMENT="1"))
            except OSError as exc:
                messagebox.showerror("更新已安装", f"请手动重新打开连接程序。\n{exc}", parent=self.root)
        self.root.destroy()


if __name__ == "__main__":
    if os.name == "nt" and "--check" not in sys.argv and "--handover" not in sys.argv:
        existing = win32gui.FindWindow("TkTopLevel", WINDOW_TITLE)
        if existing:
            if "--autostart" not in sys.argv:
                win32gui.ShowWindow(existing, win32con.SW_RESTORE)
                win32gui.BringWindowToTop(existing)
            sys.exit(0)
    root = tk.Tk()
    if "--check" in sys.argv:
        root.withdraw()
        if len(sys.argv) == 3 and sys.argv[2] != VERSION:
            sys.exit(1)
        with tempfile.TemporaryDirectory() as d:
            window = Window.__new__(Window)
            from types import SimpleNamespace
            window.bridge = SimpleNamespace(routes={})
            _, window.pin, window.token = identity(Path(d))
            window.ip = tk.StringVar(value="127.0.0.1")
            window.qr = tk.Label(root)
            window.scan_hint = tk.Label(root)
            window.legacy = tk.BooleanVar()
            window.show_code()
            assert window.image.width() > 0
            assert window.code == f"CR1:127.0.0.1:{PORT}:{window.pin}:{window.token}"
            ticket = secrets.token_hex(32)
            for first in (False, True):
                window.bridge.routes = dict(url="wss://example.invalid", ticket=ticket, relayFirst=first)
                window.show_code()
                assert window.code == f"CR2:127.0.0.1:{PORT}:{window.pin}:{window.token}:example.invalid:{ticket}"
                assert "跨网二维码" in window.scan_hint.cget("text")
            window.legacy.set(True)
            window.show_code()
            assert window.code == f"CR1:127.0.0.1:{PORT}:{window.pin}:{window.token}"
            assert "直连二维码" in window.scan_hint.cget("text")
        root.destroy()
        sys.exit(0)
    automatic = "--autostart" in sys.argv

    def launch(retries=15):
        try:
            if automatic and retries and not addresses():
                root.after(3000, launch, retries-1)
                return
            Window(root)
            if automatic:
                root.iconify()
        except Exception as exc:
            messagebox.showerror("Codex 远程", str(exc))
            root.destroy()

    if automatic:
        root.withdraw()
    launch()
    root.mainloop()
