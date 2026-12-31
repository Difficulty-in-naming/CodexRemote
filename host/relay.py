"""Outbound-only WebSocket transport for the existing pinned, end-to-end TLS protocol."""
import asyncio
import hashlib
import hmac
import ipaddress
import json
import os
import re
import socket
import sys
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.exceptions import WebSocketException


def configuration(store):
    path = store/"relay.json"
    if not path.exists():
        return None
    raw = path.read_bytes()
    if os.name == "nt":
        import win32crypt
        raw = win32crypt.CryptUnprotectData(raw, None, None, None, 0)[1]
    elif path.stat().st_mode & 0o077:
        raise ValueError("relay.json 权限需要设为 600。")
    data = json.loads(raw)
    if not re.fullmatch(r"wss://[a-zA-Z0-9.-]{1,253}", data["url"]) or not re.fullmatch("[0-9a-f]{64}", data["key"]):
        raise ValueError("云中继配置无效。")
    return data


def bundled_profile():
    if not getattr(sys, "frozen", False):
        return None
    program = Path(sys.executable)
    folder = program.parents[3] if sys.platform == "darwin" else program.parent
    path = folder / "internal-relay.json"
    return path if path.is_file() else None


def invitation(store):
    config = configuration(store)
    if not config or config["url"].lower().endswith(".workers.dev"):
        raise ValueError("需要本机自托管中继配置。")
    invite = hmac.digest(config["key"].encode(), b"codexremote/relay/register/v1", hashlib.sha256).hex()
    return {"url": config["url"], "invite": invite}


def routes(ip, store, bridge, context, status):
    direct = dict(direct=[ip], name=socket.gethostname())
    profile = bundled_profile()
    if profile:
        config = json.loads(profile.read_bytes())
        if (set(config) != {"url", "invite"} or not re.fullmatch(r"wss://[a-zA-Z0-9.-]{1,253}", config["url"])
                or not re.fullmatch("[0-9a-f]{64}", config["invite"])):
            raise ValueError("内部中继配置无效。")
    else:
        config = configuration(store)
    if not config:
        return direct, None
    link = Relay(bridge, context, config, status)
    first = not link.url.lower().endswith(".workers.dev")
    if first:
        direct["p2p"] = "tcp1"
    return dict(direct, url=link.url, ticket=link.visitor, relayFirst=first), link


def reusable():
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.setblocking(False)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    if sys.platform == "darwin":
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
    return sock


async def rendezvous(host, authorization, nonce):
    loop = asyncio.get_running_loop()
    sock = reusable()
    try:
        await loop.sock_connect(sock, (host, 443))
        local = sock.getsockname()
        reader, writer = await asyncio.open_connection(sock=sock, ssl=True, server_hostname=host, limit=8192)
    except BaseException:
        sock.close()
        raise
    try:
        writer.write((f"GET /p2p/host HTTP/1.1\r\nHost: {host}\r\nAuthorization: {authorization}\r\n"
                      f"X-Punch: {nonce}\r\nConnection: close\r\n\r\n").encode("ascii"))
        headers = await reader.readuntil(b"\r\n\r\n")
        match = re.search(rb"(?im)^X-Peer: ([0-9.]+):([0-9]{4,5})\r$", headers)
        if not headers.startswith(b"HTTP/1.1 200 ") or not match:
            raise ValueError("No peer")
        ip = ipaddress.IPv4Address(match[1].decode("ascii"))
        port = int(match[2])
        if not ip.is_global or ip.is_multicast or not 1024 <= port <= 65535:
            raise ValueError("Invalid endpoint")
        return local, (str(ip), port)
    finally:
        writer.close()


class Relay:
    def __init__(self, bridge, context, config, status):
        self.bridge, self.context, self.status = bridge, context, status
        self.url = config["url"]
        self.invite = config.get("invite")
        self.attempts = set()
        if self.invite:
            key = hmac.digest(bridge.token.encode(), b"codexremote/relay/desktop/v1", hashlib.sha256).hex()
        else:
            key = config["key"]
        self.headers = {"Authorization": "Bearer " + key}
        # This separate capability permits relay access only. Revoking the pairing changes it too.
        self.visitor = hmac.digest(bridge.token.encode(), b"codexremote/relay/visitor/v1", hashlib.sha256).hex()

    def punch(self, nonce):
        if not isinstance(nonce, str) or not re.fullmatch("[a-f0-9]{32}", nonce) or len(self.attempts) >= 8:
            return
        task = asyncio.create_task(self.connect_peer(nonce))
        self.attempts.add(task)
        task.add_done_callback(self.attempts.discard)

    async def connect_peer(self, nonce):
        async def accept(reader, writer):
            await self.bridge.accept(reader, writer, allow_pair=False, p2p=True)

        try:
            async with asyncio.timeout(14):
                local, peer = await rendezvous(self.url[6:], self.headers["Authorization"], nonce)
                loop = asyncio.get_running_loop()
                # A fast SYN can reach the other NAT before its outbound mapping exists.
                for delay in (0, 0.25, 0.6):
                    await asyncio.sleep(delay)
                    sock = reusable()
                    try:
                        sock.bind(local)
                        try:
                            await loop.sock_connect(sock, peer)
                        except ConnectionRefusedError:
                            sock.close()
                            continue
                        # Both ends connect out, but the desktop still serves its pinned TLS identity.
                        reader = asyncio.StreamReader(limit=128*1024)
                        await loop.connect_accepted_socket(
                            lambda: asyncio.StreamReaderProtocol(reader, accept), sock,
                            ssl=self.context, ssl_handshake_timeout=5)
                        return
                    except BaseException:
                        sock.close()
                        raise
        except (OSError, ValueError, asyncio.IncompleteReadError, asyncio.LimitOverrunError):
            return

    async def run(self):
        async def accept(reader, writer):
            await self.bridge.accept(reader, writer, allow_pair=False)

        async with await asyncio.start_server(accept, "127.0.0.1", 0, ssl=self.context,
                                               ssl_handshake_timeout=10, limit=128*1024) as listener:
            port = listener.sockets[0].getsockname()[1]
            delay = 1
            while True:
                streams = set()
                try:
                    headers = {**self.headers, "X-Visitor": self.visitor}
                    if self.invite:
                        headers["X-Invite"] = self.invite
                    async with connect(self.url+"/host", additional_headers=headers, compression=None,
                                       max_size=128, close_timeout=2) as control:
                        delay = 1
                        self.status("云中继就绪")
                        async for channel in control:
                            if isinstance(channel, str) and re.fullmatch("[0-9a-f-]{36}", channel) and len(streams)<24:
                                task = asyncio.create_task(self.stream(channel, port))
                                streams.add(task)
                                task.add_done_callback(streams.discard)
                except (OSError, WebSocketException, TimeoutError):
                    pass
                finally:
                    pending = streams | self.attempts
                    for task in pending:
                        task.cancel()
                    await asyncio.gather(*pending, return_exceptions=True)
                self.status("云中继重连中，直连可用")
                await asyncio.sleep(delay)
                delay = min(60, delay*2)

    async def stream(self, channel, port):
        try:
            async with connect(self.url+"/data/"+channel, additional_headers=self.headers,
                               compression=None, close_timeout=2, max_size=65536) as ws:
                reader, writer = await asyncio.open_connection("127.0.0.1", port)

                async def upstream():
                    while data := await reader.read(65536):
                        await ws.send(data)

                async def downstream():
                    async for data in ws:
                        if not isinstance(data, bytes):
                            break
                        writer.write(data)
                        await writer.drain()

                pumps = [asyncio.create_task(upstream()), asyncio.create_task(downstream())]
                try:
                    await asyncio.wait(pumps, return_when=asyncio.FIRST_COMPLETED)
                finally:
                    writer.close()
                    for task in pumps:
                        task.cancel()
                    await asyncio.gather(*pumps, return_exceptions=True)
        except (OSError, WebSocketException, TimeoutError):
            pass
