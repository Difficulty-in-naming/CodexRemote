"""One paired phone, one active project. Unity renders; FFmpeg emits Annex B access units."""
import asyncio
import contextlib
import json
import os
import re
import secrets
import shutil
import struct
import subprocess
import sys
import time
from fractions import Fraction
from pathlib import Path

import av


def message(kind, **data):
    return (json.dumps(dict(type=kind, **data), ensure_ascii=False, separators=(",", ":")) + "\n").encode()


def unity_cli():
    if os.name == "nt":
        local = Path(os.environ["LOCALAPPDATA"])
        for path in (local/"Microsoft/WindowsApps/unity.exe", local/"Unity/bin/unity.exe"):
            if path.is_file():
                return str(path)
    path = shutil.which("unity")
    if not path and sys.platform == "darwin":
        path = shutil.which("unity", path=f"/opt/homebrew/bin:/usr/local/bin:{Path.home()}/.local/bin")
    if not path or (os.name == "nt" and Path(path).parent.name.lower() == "editor"):
        raise ValueError("找不到 Unity CLI。请在电脑上确认 unity --version 可用，再重启连接程序。")
    return path


async def cli(*args, timeout=40):
    proc = await asyncio.create_subprocess_exec(unity_cli(), *args, "--format", "json", "--non-interactive",
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE,
        creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
    try:
        output, error = await asyncio.wait_for(proc.communicate(), timeout)
    except TimeoutError as exc:
        raise ValueError("等待 Unity 超时，请检查电脑上的弹窗和编译状态。") from exc
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()
    try:
        result = json.loads(output)
    except ValueError:
        if not proc.returncode and args[:3] == ("command", "editor.playmode", "start"):
            return
        raise ValueError("Unity CLI：" + (error or output).decode("utf8", "replace")[:200]) from None
    if proc.returncode or (isinstance(result, dict) and result.get("success") is False):
        failure = (result.get("errors") or [{}])[0] if isinstance(result, dict) else {}
        code = failure.get("code")
        if args[0] == "status" and code == "STATUS_NO_INSTANCES":
            return result["data"]
        if code in ("OPEN_BLOCKED_BY_DIALOG", "AWAITING_INPUT"):
            raise ValueError("请先处理电脑上的 Unity 弹窗，再点重新连接。")
        if code == "READY_TIMEOUT":
            raise ValueError("Unity 仍在启动，请检查导入进度和编译错误后重连。")
        raise ValueError("Unity：" + (failure.get("message") or error.decode("utf8", "replace") or str(result))[:200])
    return result["data"] if args[0] != "command" else result


async def unity(root, *args):
    return await cli("command", *args, "--project-path", str(root))


@contextlib.asynccontextmanager
async def game_view(root, edge):
    nonce = secrets.token_hex(16)
    future = asyncio.get_running_loop().create_future()

    async def attach(reader, writer):
        try:
            hello = await asyncio.wait_for(reader.readline(), 4)
            key, *sizes = hello.decode("ascii").split()
            if key == nonce and not future.done() and len(sizes) == 4:
                future.set_result((reader, writer, *map(int, sizes)))
                return
        except (TimeoutError, OSError, ValueError):
            pass
        writer.close()

    listener = await asyncio.start_server(attach, "127.0.0.1", 0)
    try:
        args = [listener.sockets[0].getsockname()[1], nonce, edge]
        result = await unity(root, "script", "run", "--file", str(Path(__file__).with_name("GameView.cs")),
                             "--entry", "CodexGameView.Start", "--args", json.dumps(args))
        if result["result"] is None:
            raise ValueError("Unity 尚未进入运行模式，请稍后重试。")
        session = await asyncio.wait_for(future, 6)
        listener.close()
        yield *session, result["result"]
    finally:
        listener.close()
        if future.done() and not future.cancelled():
            future.result()[1].close()
        else:
            future.cancel()


class Encoder:
    def __init__(self, codec, w, h):
        self.codec = codec
        mac = sys.platform == "darwin"
        self.name = codec + ("_videotoolbox" if mac else "_nvenc")
        self.context = ctx = av.CodecContext.create(self.name, "w")
        ctx.width, ctx.height = w, h
        ctx.pix_fmt = "yuv420p" if mac else "rgba"
        ctx.time_base, ctx.framerate = Fraction(1, 60), Fraction(60, 1)
        ctx.gop_size, ctx.max_b_frames = 60, 0
        ctx.options = (dict(realtime="1", allow_sw="0") if mac else
                       dict(preset="p2", tune="ull", rc="cbr", zerolatency="1", delay="0"))
        self.rate = 0
        self.index = 0

    def encode(self, pixels, rate):
        ctx = self.context
        if rate != self.rate:
            # libavcodec reads the new rate on the next frame, preserving the hardware session.
            ctx.bit_rate = ctx.max_bit_rate = rate * 1000
            ctx.rc_buffer_size = rate * 1000 // 12
            self.rate = rate
        frame = av.VideoFrame.from_bytes(pixels, ctx.width, ctx.height, "rgba")
        frame.pts = self.index
        self.index += 1
        packets = ctx.encode(frame)
        if len(packets) != 1 or not 0 < packets[0].size <= 2**21:
            raise ValueError(self.name + " 未返回有效的低延迟视频帧。")
        return bytes(packets[0])


class Play:
    def __init__(self, phone, out):
        self.phone, self.out = phone, out
        self.sent = 0
        self.ack = 0
        self.fps = 60
        self.rate = 3600
        self.times = {}
        self.last_change = time.monotonic()
        self.paused = False
        self.latest = asyncio.Queue(maxsize=1)
        self.delay = None

    async def prepare(self, root, start):
        instances = (await cli("status", "--project-path", str(root)))["instances"]
        editor = next((i for i in instances if Path(i["projectPath"]).resolve() == root
                       and i.get("role", "main") == "main"), None)
        if not editor:
            if not start or self.phone.at_eof() or self.out.is_closing():
                return False
            self.out.write(message("alive", message="正在打开 Unity 工程…"))
            await self.out.drain()
            await cli("open", str(root), "--until-ready", "--timeout", "300", timeout=325)
        elif editor["state"] != "ready":
            self.out.write(message("alive", message="正在等待 Unity 就绪…"))
            await cli("status", "--project-path", str(root), "--until-ready", "--timeout", "120", timeout=135)

        requested = False
        async with asyncio.timeout(120):
            while not self.phone.at_eof() and not self.out.is_closing():
                status = await unity(root, "editor", "status")
                if Path(status["projectPath"]).resolve() != root:
                    raise ValueError("会话与 Unity 窗口不匹配。")
                if not (status.get("compiling") or status.get("domainReloadInProgress")):
                    if status["playMode"] == "playing":
                        return True
                    if status["playMode"] == "paused":
                        raise ValueError("请先在电脑上恢复 Unity 运行。")
                    if not start:
                        return False
                    if not requested and status["playMode"] == "stopped":
                        if self.phone.at_eof() or self.out.is_closing():
                            return False
                        self.out.write(message("alive", message="正在进入运行模式…"))
                        await unity(root, "editor.playmode", "start")
                        requested = True
                await asyncio.sleep(.5)

    async def run(self, root, hello, relay):
        if not (root/"ProjectSettings"/"ProjectVersion.txt").is_file():
            raise ValueError("请从 Unity 项目的会话进入试玩。")
        # Import and domain reload can outlast the phone's initial 65-second socket timeout.
        task = asyncio.create_task(self.prepare(root, hello.get("start") is True))
        try:
            while not task.done():
                done, _ = await asyncio.wait([task], timeout=10)
                if done:
                    break
                if self.phone.at_eof() or self.out.is_closing():
                    return
                self.out.write(message("alive"))
                await self.out.drain()
            if not task.result():
                if not self.phone.at_eof() and not self.out.is_closing():
                    self.out.write(message("idle", project=root.name))
                return
        except TimeoutError as exc:
            raise ValueError("Unity 未进入运行模式，请检查电脑上的编译错误或弹窗。") from exc
        finally:
            if not task.done():
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)
        if relay:
            self.rate, self.fps = 1200, 30
        async with game_view(root, 864 if relay else 1152) as (frames, self.control, w, h, width, height, scene):
            self.info = dict(w=w, h=h, scene=scene, width=width, height=height, project=root.name)
            self.out.write(message("readyGame", keepSnapshots=True, **self.info))
            await self.out.drain()
            self.control.write(struct.pack("<iiiff", 0, 0, self.fps, 0, 0))
            tasks = [asyncio.create_task(job) for job in (
                self.receive(root), self.capture(frames, w, h), self.stream(w, h, hello.get("hevc") is True))]
            try:
                done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    task.result()
            finally:
                for task in tasks:
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)

    def adapt(self, ack):
        if not isinstance(ack, int) or not self.ack < ack <= self.sent:
            return
        now = time.monotonic()
        lag = now - self.times[ack]
        self.delay = lag if self.delay is None else .8*self.delay + .2*lag
        for i in range(self.ack + 1, ack + 1):
            self.times.pop(i)
        self.ack = ack
        if now - self.last_change < 4:
            return
        rate = self.rate
        if self.delay > .19:
            rate = max(600, rate//2)
        elif self.delay < .09:
            rate = min(3600, rate*2)
        if rate != self.rate:
            self.last_change = now
            self.rate = rate
            self.fps = 60 if rate >= 2400 else 30 if rate >= 900 else 18

    async def receive(self, root):
        last = 0
        while raw := await asyncio.wait_for(self.phone.readline(), 12):
            data = json.loads(raw)
            if not isinstance(data, dict):
                return
            op = data.get("op")
            if op == "touch":
                seq, phase, finger = (data.get(k) for k in ("seq", "phase", "finger"))
                x, y = data.get("x"), data.get("y")
                if not (all(type(v) is int for v in (seq, phase, finger)) and last < seq <= 2147483647
                        and 1 <= phase <= 4 and 1 <= finger <= 32
                        and all(type(v) in (float, int) and 0 <= v <= 1 for v in (x, y))):
                    return
                if not self.paused:
                    self.control.write(struct.pack("<iiiff", seq, phase, finger, x, y))
                last = seq
            elif op == "ack":
                self.adapt(data.get("frame"))
                self.control.write(struct.pack("<iiiff", 0, 0, self.fps, 0, 0))
                if self.paused:
                    self.out.write(message("alive"))
                    await self.out.drain()
            elif op == "pause":
                self.paused = data.get("paused") is True
                self.control.write(struct.pack("<iiiff", 0, 5, int(self.paused), 0, 0))
                self.out.write(message("pause", paused=self.paused))
            elif op == "stop":
                self.control.write(struct.pack("<iiiff", 0, 6, 0, 0, 0))
                await self.control.drain()
                self.out.write(message("stopping"))
                await self.out.drain()
                return
            elif op == "snapshot":
                size = data.get("size")
                if type(size) is not int or not 0 < size <= 2**21:
                    return
                photo = await asyncio.wait_for(self.phone.readexactly(size), 12)
                path = await asyncio.to_thread(save_photo, root, photo)
                keep = data.get("keep") is True
                self.out.write(message("snapshot", path=str(path), keep=keep, **self.info))
                await self.out.drain()
                if not keep:
                    return
                continue
            else:
                return
            await self.control.drain()

    async def capture(self, frames, w, h):
        while True:
            packet = await frames.readexactly(4+w*h*4)
            if self.latest.full():
                self.latest.get_nowait()
            self.latest.put_nowait(packet)

    async def stream(self, w, h, hevc):
        enc = None
        while True:
            try:
                packet = await asyncio.wait_for(self.latest.get(), 10)
            except TimeoutError:
                if self.paused:
                    continue
                raise
            if self.sent - self.ack >= 7 or self.paused:
                continue
            mark = struct.unpack_from("<I", packet)[0]
            try:
                if enc is None:
                    enc = Encoder("hevc" if hevc else "h264", w, h)
                data = await asyncio.wait_for(asyncio.to_thread(enc.encode, packet[4:], self.rate), 5)
            except (TimeoutError, av.FFmpegError, ValueError, OSError) as error:
                if not hevc or self.sent:
                    raise ValueError("视频编码失败，请检查硬件编码器：" + str(error)[:150]) from error
                enc = None
                hevc = False
                continue
            self.sent += 1
            self.times[self.sent] = time.monotonic()
            # Keep small frames in a single TLS write across the ADB tunnel.
            header = message("frame", size=len(data), frame=self.sent, seq=mark, codec=enc.codec,
                             encoder=enc.name, kbps=enc.rate)
            self.out.write(header + data)
            await asyncio.wait_for(self.out.drain(), 5)


def feedback_input(history, tid, text):
    items = [dict(type="text", text=text)]
    if not tid or "![试玩截图](" not in text:
        return items
    record = history.state.execute("SELECT cwd FROM threads WHERE id=?", (tid,)).fetchone()
    if not record:
        raise ValueError("原会话已不可用。")
    root = Path(record[0].removeprefix("\\\\?\\")).resolve()
    for name in re.findall(r"!\[试玩截图\]\((.+?/Temp/CodexPlay/[0-9a-f]{24}\.jpg)\)", text):
        path = Path(name)
        if not path.is_absolute() or path.resolve().parent != root/"Temp"/"CodexPlay" or not path.is_file():
            raise ValueError("试玩截图已失效，请重新截图或移除截图链接。")
        items.append(dict(type="localImage", path=str(path)))
    return items


def save_photo(root, data):
    from io import BytesIO
    from PIL import Image
    directory = root/"Temp"/"CodexPlay"
    if directory.resolve() != root.resolve()/"Temp"/"CodexPlay":
        raise ValueError("试玩目录不可用。")
    directory.mkdir(parents=True, exist_ok=True)
    path = directory/(secrets.token_hex(12)+".jpg")
    with Image.open(BytesIO(data), formats=["JPEG"]) as image:
        if max(image.size) > 2048:
            raise ValueError("截图尺寸过大。")
        image.convert("RGB").save(path, quality=95)
    return path
