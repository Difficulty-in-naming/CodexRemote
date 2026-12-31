"""Outbound-only WebSocket transport for the existing pinned, end-to-end TLS protocol."""
import asyncio
import hashlib
import hmac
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
    return dict(direct, url=link.url, ticket=link.visitor, relayFirst=first), link


class Relay:
    def __init__(self, bridge, context, config, status):
        self.bridge, self.context, self.status = bridge, context, status
        self.url = config["url"]
        self.invite = config.get("invite")
        if self.invite:
            key = hmac.digest(bridge.token.encode(), b"codexremote/relay/desktop/v1", hashlib.sha256).hex()
        else:
            key = config["key"]
        self.headers = {"Authorization": "Bearer " + key}
        # This separate capability permits relay access only. Revoking the pairing changes it too.
        self.visitor = hmac.digest(bridge.token.encode(), b"codexremote/relay/visitor/v1", hashlib.sha256).hex()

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
                    for task in streams:
                        task.cancel()
                    await asyncio.gather(*streams, return_exceptions=True)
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
