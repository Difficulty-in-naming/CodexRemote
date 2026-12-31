"""Exercise the standalone relay without real pairing credentials."""
import asyncio
import json
import logging
import os
import secrets
import sys
import tempfile
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import InvalidStatus

from ci.internal import package
from host import relay as client
sys.path.insert(0, str(Path(__file__).parent / "relay"))
from selfhost import Relay


def internal(tmp, key):
    public = tmp / "public.zip"
    with zipfile.ZipFile(public, "w") as bundle:
        bundle.writestr("CodexRemote-Connect.exe", b"test")
    assert client.bundled_profile() is None
    assert client.configuration(tmp) is None
    config = {"url": "wss://example.invalid", "key": key}
    raw = json.dumps(config).encode()
    if os.name == "nt":
        import win32crypt
        raw = win32crypt.CryptProtectData(raw, "Test", None, None, None, 0)
    with open(tmp / "relay.json", "xb", opener=lambda p, flags: os.open(p, flags, 0o600)) as file:
        file.write(raw)
    try:
        package(public, tmp, config)
    except ValueError:
        pass
    else:
        raise AssertionError("Host credentials must never be packaged")
    private = package(public, tmp, client.invitation(tmp))
    with zipfile.ZipFile(public) as bundle:
        assert "internal-relay.json" not in bundle.namelist()
    with zipfile.ZipFile(private) as bundle:
        profile = bundle.read("internal-relay.json")
        assert set(json.loads(profile)) == {"url", "invite"} and key.encode() not in profile
        bundle.extract("internal-relay.json", tmp)
    desktops = []
    for system, exe in (("win32", "program.exe"), ("darwin", "program.app/Contents/MacOS/program")):
        bridge = SimpleNamespace(token=secrets.token_urlsafe(32))
        with (patch.object(sys, "frozen", True, create=True), patch.object(sys, "platform", system),
              patch.object(sys, "executable", str(tmp / exe))):
            routes, link = client.routes("127.0.0.1", tmp, bridge, None, None)
        assert routes["relayFirst"] and routes["ticket"] == link.visitor and routes["p2p"] == "tcp1"
        assert link.invite not in str(routes) and bridge.token not in str(routes)
        desktops.append(link)
    return desktops


async def check():
    key = secrets.token_hex(32)
    with tempfile.TemporaryDirectory() as folder:
        first, other_link = internal(Path(folder), key)
    ticket, other_ticket = first.visitor, other_link.visitor
    first_key = first.headers["Authorization"].removeprefix("Bearer ")
    second = other_link.headers["Authorization"].removeprefix("Bearer ")
    assert first_key != second and ticket != other_ticket
    relay = Relay(key)
    assert first.invite == other_link.invite == relay.invite
    async with serve(relay.handle, "127.0.0.1", 0, process_request=relay.request) as server:
        url = "ws://127.0.0.1:" + str(server.sockets[0].getsockname()[1])

        def open_socket(path, credential, visitor=ticket, invite=None):
            headers = {"Authorization": "Bearer " + credential}
            if path == "/host":
                headers["X-Visitor"] = visitor
            if invite:
                headers["X-Invite"] = invite
            return connect(url + path, additional_headers=headers, compression=None)

        async def rejected(path, credential, status, invite=None):
            try:
                async with open_socket(path, credential, invite=invite):
                    raise AssertionError("Unexpected access: " + path)
            except InvalidStatus as error:
                assert error.response.status_code == status

        async def meet(role, credential, port, ip="1.1.1.1"):
            r, w = await asyncio.open_connection("127.0.0.1", server.sockets[0].getsockname()[1])
            w.write((f"GET /p2p/{role} HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer {credential}\r\n"
                     f"X-Punch: {nonce}\r\nX-Real-IP: {ip}\r\nX-Real-Port: {port}\r\n\r\n").encode())
            data = await r.readuntil(b"\r\n\r\n")
            w.close()
            return data

        await rejected("/phone", ticket, 403)
        await rejected("/host", ticket, 403)
        await rejected("/host", first_key, 403, secrets.token_hex(32))
        async with open_socket("/host", key, secrets.token_hex(32)) as legacy:
            await legacy.close()
        async with open_socket("/host", first_key, ticket, first.invite) as host:
            await rejected("/phone", key, 403)
            await rejected("/phone", first.invite, 403)
            await rejected("/host", second, 409, first.invite)
            async with (open_socket("/host", second, other_ticket, other_link.invite) as other,
                        open_socket("/phone", other_ticket) as mobile,
                        open_socket("/phone", ticket) as phone):
                path = "/data/" + await host.recv()
                other_path = "/data/" + await other.recv()
                nonce = secrets.token_hex(16)
                assert b"403 " in await meet("phone", first_key, 10001)
                assert b"400 " in await meet("phone", ticket, 10001, "127.0.0.1")
                assert b"400 " in await meet("host", first_key, 443)
                a, b, c, d = await asyncio.gather(meet("phone", ticket, 10001), meet("host", second, 10002),
                                                  meet("host", first_key, 10003), meet("phone", other_ticket, 10004))
                for packet, expected in zip((a, b, c, d), (10003, 10004, 10001, 10002)):
                    assert packet.startswith(b"HTTP/1.1 200 ")
                    assert f"X-Peer: 1.1.1.1:{expected}\r\n".encode() in packet
                assert not any(room.meetings for room in relay.rooms.values())
                await rejected(path, ticket, 403)
                await rejected(path, second, 409)
                await rejected(other_path, first_key, 409)
                await rejected(path, first.invite, 403)
                async with open_socket(path, first_key) as data, open_socket(other_path, second) as stream:
                    assert await phone.recv() == "ready"
                    assert await mobile.recv() == "ready"
                    await rejected(path, first_key, 409)
                    block = secrets.token_bytes(65536)
                    await phone.send(block)
                    assert await data.recv() == block
                    await data.send(block)
                    await data.send(b"tail")
                    received = bytearray()
                    while len(received) < len(block) + 4:
                        frame = await phone.recv()
                        assert isinstance(frame, bytes) and 0 < len(frame) <= 32768
                        received.extend(frame)
                    assert received == block + b"tail"
                    async with open_socket("/host", first_key, secrets.token_hex(32), first.invite):
                        await host.wait_closed()
                        await phone.wait_closed()
                        await data.wait_closed()
                        await rejected("/phone", ticket, 403)
                        await mobile.send(b"still connected")
                        assert await stream.recv() == b"still connected"
    assert not relay.rooms
    print("OK: private packaging, two isolated desktops, access checks, bounded frames and disconnect")


if __name__ == "__main__":
    logging.getLogger("websockets.server").setLevel(logging.CRITICAL)
    asyncio.run(asyncio.wait_for(check(), 12))
