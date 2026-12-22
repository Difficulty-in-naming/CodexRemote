import asyncio
import base64
import datetime as dt
import errno
import ipaddress
import os
import queue
import re
import secrets
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import tkinter as tk
from pathlib import Path
from tkinter import messagebox, ttk

import qrcode
if os.name == "nt":
    import win32crypt
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from server import Bridge, VERSION

PORT = 47653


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
        ips = addresses()
        if not ips:
            raise ValueError("请先连接局域网或私人 VPN，再打开连接程序。")
        root.title(f"Codex 远程 · {VERSION}")
        root.configure(bg="#141414")
        root.resizable(False, False)
        def label(text, size, color="#ffffff"):
            font = ("PingFang SC", size+3) if sys.platform == "darwin" else ("Microsoft YaHei UI", size)
            t = tk.Label(root, text=text, font=font, fg=color, bg="#141414")
            t.pack(padx=25, pady=3)
            return t
        label("", 4)
        label("连接 Android 手机", 17)
        label("手机和电脑接入同一网络，用应用扫码", 10, "#bbbbbb")
        self.ip = ttk.Combobox(root, values=ips, state="readonly", justify="center", width=29)
        self.address_file = self.store / "address.txt"
        last = self.address_file.read_text().strip() if self.address_file.exists() else None
        self.ip.set(last if last in ips else ips[0])
        self.ip.pack(pady=12)
        self.ip.bind("<<ComboboxSelected>>", lambda _: self.run())
        self.qr = tk.Label(root, bd=0, bg="white")
        self.qr.pack()
        self.status = label("准备连接…", 11, "#86d9ae")
        label("配对码可控制本机 Codex，请勿分享", 10, "#bbbbbb")
        buttons = tk.Frame(root, bg="#141414")
        buttons.pack(pady=(10,20))
        self.copy_button = ttk.Button(buttons, text="复制配对码", command=self.copy)
        self.reset_button = ttk.Button(buttons, text="撤销配对", command=self.reset)
        for button in (self.copy_button, self.reset_button):
            button.pack(side="left", padx=6)
        root.protocol("WM_DELETE_WINDOW", self.close)
        threading.Thread(target=self.loop.run_forever, daemon=True).start()
        if "--handover" in sys.argv:
            self.ip.configure(state="disabled")
            self.copy_button.configure(state="disabled")
            self.reset_button.configure(state="disabled")
            self.qr.configure(text="新版接管中 · 旧任务结束后请关闭旧窗口", bg="#141414", fg="#bbbbbb")
            asyncio.run_coroutine_threadsafe(self.bind(self.ip.get(), True), self.loop)
        else:
            self.run()
        self.poll()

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
        self.show_code()
        self.status.configure(text="准备连接…")
        asyncio.run_coroutine_threadsafe(self.bind(self.ip.get()), self.loop)

    def show_code(self):
        ip = self.ip.get()
        self.code = f"CR1:{ip}:{PORT}:{self.pin}:{self.token}"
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
            if self.listener:
                self.listener.close()
                for w in list(self.bridge.connected):
                    w.close()
                await self.listener.wait_closed()
            self.bridge.token = self.token
            async def listen(port):
                return await asyncio.start_server(self.bridge.accept, ip, port, ssl=self.ctx,
                                                  ssl_handshake_timeout=6, limit=128*1024)
            if handover:
                pairing = self.store / "pairing.bin"
                stamp = pairing.stat().st_mtime_ns
                self.listener = await listen(PORT+1)
                self.messages.put("新版已就绪，等待手机连接")
                while True:
                    await asyncio.sleep(2)
                    if not pairing.exists() or pairing.stat().st_mtime_ns != stamp:
                        self.listener.close()
                        for w in list(self.bridge.connected):
                            w.close()
                        raise ValueError("旧窗口已撤销配对，请重启新版连接程序。")
                    try:
                        main = await listen(PORT)
                    except OSError as exc:
                        if exc.errno in (errno.EADDRINUSE, 10048):
                            continue
                        raise
                    # Retire just the temporary listener, keeping active sessions intact.
                    self.listener.close()
                    self.listener = main
                    self.messages.put(None)
                    break
            else:
                self.listener = await listen(PORT)
            self.address_file.write_text(ip)
            if not self.bridge.connected:
                self.messages.put("等待手机连接")
        except Exception as err:
            self.messages.put(str(err)[:80])

    def poll(self):
        while not self.messages.empty():
            message = self.messages.get()
            if message is None:
                self.ip.configure(state="readonly")
                self.copy_button.configure(state="normal")
                self.reset_button.configure(state="normal")
                self.show_code()
            else:
                self.status.configure(text=message, wraplength=320)
        self.root.after(300, self.poll)

    def close(self):
        if self.bridge and self.bridge.codex.running:
            if not messagebox.askokcancel("关闭连接", "还有手机发起的任务在执行，退出可能中断任务。仍要退出吗？"):
                return
        self.root.destroy()
        self.loop.call_soon_threadsafe(self.loop.stop)


if __name__ == "__main__":
    root = tk.Tk()
    if "--check" in sys.argv:
        root.withdraw()
        with tempfile.TemporaryDirectory() as d:
            window = Window.__new__(Window)
            _, window.pin, window.token = identity(Path(d))
            window.ip = tk.StringVar(value="127.0.0.1")
            window.qr = tk.Label(root)
            window.show_code()
            assert window.image.width() > 0
        root.destroy()
        sys.exit(0)
    try:
        window = Window(root)
        root.mainloop()
    except Exception as exc:
        messagebox.showerror("Codex 远程", str(exc))
