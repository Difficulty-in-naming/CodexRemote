"""One explicitly authorized phone, on a separate pinned TLS stream."""
import asyncio
import hmac
import json
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import time
from pathlib import Path

if os.name == "nt":
    import win32api
    import win32con
    import win32job
    process_errors = (OSError, win32api.error)
else:
    process_errors = (OSError,)


LIMIT = 65536
TIMEOUT = 60


def launch(command, target):
    if not isinstance(command, str) or not command.strip() or len(command) > 16000 or "\0" in command:
        raise ValueError("请输入 1 至 16000 个字符的命令。")
    if not isinstance(target, str) or target and not re.fullmatch(r"[\w.][\w.@:-]{0,254}", target):
        raise ValueError("SSH 目标请用主机别名或 user@host，不要填参数。")
    if target:
        ssh = shutil.which("ssh")
        if not ssh:
            raise ValueError("这台电脑没有安装 SSH 客户端。")
        return [ssh, "-T", "-oBatchMode=yes", "-oStrictHostKeyChecking=yes", "-oConnectTimeout=10",
                "-oClearAllForwardings=yes", "--", target, command], b""
    if os.name == "nt":
        shell = shutil.which("pwsh") or shutil.which("powershell")
        if not shell:
            raise ValueError("电脑上未找到 PowerShell。")
        # Keep multiline commands and quotes intact without putting them on the process command line.
        script = ("[Console]::InputEncoding = [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); "
                  "& ([scriptblock]::Create([Console]::In.ReadToEnd())); "
                  "if ($LASTEXITCODE) { exit $LASTEXITCODE }; if ($Error.Count) { exit 1 }")
        return [shell, "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script], command.encode()
    return ["/bin/zsh", "-f", "-s"], command.encode()


async def execute(cwd, command, target):
    argv, data = launch(command, target)
    options = dict(creationflags=subprocess.CREATE_NO_WINDOW) if os.name == "nt" else dict(start_new_session=True)
    proc = await asyncio.create_subprocess_exec(*argv, cwd=cwd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                                stderr=subprocess.STDOUT, **options)
    job = None
    output = bytearray()
    try:
        if os.name == "nt" and proc.returncode is None:
            job = win32job.CreateJobObject(None, "")
            limits = win32job.QueryInformationJobObject(job, win32job.JobObjectExtendedLimitInformation)
            limits["BasicLimitInformation"]["LimitFlags"] = win32job.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            win32job.SetInformationJobObject(job, win32job.JobObjectExtendedLimitInformation, limits)
            handle = win32api.OpenProcess(win32con.PROCESS_SET_QUOTA | win32con.PROCESS_TERMINATE, False, proc.pid)
            try:
                win32job.AssignProcessToJobObject(job, handle)
            finally:
                handle.Close()
        async with asyncio.timeout(TIMEOUT):
            proc.stdin.write(data)
            proc.stdin.close()
            while chunk := await proc.stdout.read(8192):
                output.extend(chunk)
                if len(output) > LIMIT:
                    return dict(error="输出超过 64 KB，已停止。", output=output[:LIMIT].decode(errors="replace"))
            return dict(exit=await proc.wait(), output=output.decode(errors="replace"))
    except TimeoutError:
        return dict(error=f"运行超过 {TIMEOUT} 秒，已停止。", output=output.decode(errors="replace"))
    finally:
        if job is not None:
            job.Close()
        if os.name != "nt":
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if proc.returncode is None:
            proc.kill()
        # Drain a full pipe before waiting for the subprocess transport to close.
        while await proc.stdout.read(8192):
            pass
        await proc.wait()


class Terminal:
    def __init__(self, bridge):
        self.bridge = bridge
        self.code = self.access = ""
        self.writer = None

    def issue(self):
        if self.code or self.access:
            return
        self.code = f"{secrets.randbelow(100000000):08d}"
        self.attempts = 5
        self.expires = time.monotonic() + 120
        self.timer = asyncio.get_running_loop().call_later(120, self.revoke)
        self.bridge.status(("terminal", self.code))

    def revoke(self):
        if self.code:
            self.timer.cancel()
        if self.writer:
            self.writer.transport.abort()
        self.code = self.access = ""
        self.bridge.status(("terminal", ""))

    def authorize(self, access, code):
        if not isinstance(access, str) or not re.fullmatch("[0-9a-f]{32}", access):
            return False
        if self.access:
            return hmac.compare_digest(self.access, access)
        if self.code and code and time.monotonic() < self.expires:
            self.attempts -= 1
            if isinstance(code, str) and code.isascii() and hmac.compare_digest(self.code, code):
                self.timer.cancel()
                self.code = ""
                self.access = access
                self.bridge.status(("terminal", "enabled"))
                return True
            if not self.attempts:
                self.revoke()
        return False

    async def serve(self, reader, writer, hello):
        async def send(kind, **fields):
            writer.write((json.dumps(dict(type=kind, **fields), ensure_ascii=False)+"\n").encode())
            await asyncio.wait_for(writer.drain(), 10)

        if not self.authorize(hello.get("access"), hello.get("code")):
            await send("locked")
            return
        if self.writer:
            await send("error", message="终端正在使用，请先关闭上一个窗口。")
            return
        tid = hello.get("id", "")
        cwd = Path.home()
        if tid != "":
            row = self.bridge.db.state.execute(
                "SELECT cwd FROM threads WHERE id=? AND archived=0", (tid,)
            ).fetchone() if isinstance(tid, str) and tid in self.bridge.chats else None
            if not row or not Path(row[0]).is_dir():
                await send("error", message="会话目录不可用，请从聊天列表打开终端。")
                return
            cwd = Path(row[0].removeprefix("\\\\?\\"))
        self.writer = writer
        try:
            await send("terminal", host=socket.gethostname(), cwd=str(cwd), shell="PowerShell" if os.name=="nt" else "zsh")
            while not writer.is_closing():
                raw = await asyncio.wait_for(reader.readline(), 300)
                if not raw or writer.is_closing():
                    return
                req = json.loads(raw)
                if not isinstance(req, dict) or req.get("op") != "run" or req.get("mode") not in ("local", "ssh"):
                    return
                target = req.get("target") if req["mode"] == "ssh" else ""
                if req["mode"] == "ssh" and not target:
                    await send("result", error="请输入 SSH 主机。")
                    continue
                task = asyncio.create_task(execute(cwd, req.get("command"), target))
                closed = asyncio.create_task(reader.read(1))
                try:
                    done, _ = await asyncio.wait((task, closed), return_when=asyncio.FIRST_COMPLETED)
                    if closed in done or writer.is_closing():
                        return
                    try:
                        result = task.result()
                    except ValueError as e:
                        result = dict(error=str(e))
                    except process_errors:
                        result = dict(error="进程启动失败，请检查工作目录和执行权限。")
                finally:
                    closed.cancel()
                    task.cancel()
                    await asyncio.gather(closed, task, return_exceptions=True)
                await send("result", **result)
        finally:
            self.writer = None
