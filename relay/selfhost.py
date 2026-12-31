"""One isolated room per desktop credential, behind a TLS reverse proxy."""
import asyncio
import hashlib
import hmac
import ipaddress
import logging
import os
import re
import uuid
from pathlib import Path

from websockets.asyncio.server import serve
from websockets.exceptions import ConnectionClosed

KEY = re.compile(r"[0-9a-f]{64}")
MOBILE_CHUNK = 32768
MAX_DESKTOPS = 64


async def copy_frames(source, target):
    to_phone = target.request.path == "/phone"
    try:
        async for data in source:
            if not isinstance(data, bytes):
                await source.close(1008, "Binary only")
                break
            # Android's 64 KiB receive buffer includes the header on partial reads.
            if to_phone and len(data) > MOBILE_CHUNK:
                for offset in range(0, len(data), MOBILE_CHUNK):
                    await target.send(data[offset:offset + MOBILE_CHUNK])
            else:
                await target.send(data)
    except ConnectionClosed:
        pass
    finally:
        await target.close()


class Room:
    def __init__(self):
        self.control = None
        self.phones = set()
        self.pending = {}
        self.meetings = {}

    @property
    def visitor(self):
        if self.control is not None:
            return self.control.request.headers["X-Visitor"]

    def disconnect(self):
        phones = list(self.phones)
        for _, _, waiting in self.meetings.values():
            if not waiting.done():
                waiting.set_result(None)
        self.meetings.clear()
        for peer in self.pending.values():
            peer.cancel()
        self.pending.clear()
        self.phones.clear()
        return asyncio.gather(*(phone.close(4002, "Host offline") for phone in phones))

    async def meet(self, ws, request, role):
        # Only the reverse proxy supplies the observed address. Neither peer chooses a target.
        try:
            nonce, = request.headers.get_all("X-Punch")
            address, = request.headers.get_all("X-Real-IP")
            number, = request.headers.get_all("X-Real-Port")
            ip = ipaddress.IPv4Address(address)
            port = int(number)
            if (not re.fullmatch("[a-f0-9]{32}", nonce) or not ip.is_global or ip.is_multicast
                    or not 1024 <= port <= 65535):
                return ws.respond(400, "Invalid endpoint")
        except ValueError:
            return ws.respond(400, "Invalid endpoint")
        local = f"{ip}:{port}"
        match = self.meetings.get(nonce)
        if match:
            other, peer, waiting = match
            if other == role or waiting.done():
                return ws.respond(409, "Conflict")
            waiting.set_result(local)
        else:
            if len(self.meetings) >= 24:
                return ws.respond(429, "Busy")
            waiting = asyncio.get_running_loop().create_future()
            entry = (role, local, waiting)
            self.meetings[nonce] = entry
            try:
                peer = await asyncio.wait_for(waiting, 6)
                if not peer:
                    return ws.respond(409, "Host changed")
            except TimeoutError:
                return ws.respond(408, "Expired")
            finally:
                if self.meetings.get(nonce) is entry:
                    del self.meetings[nonce]
        response = ws.respond(200, "")
        response.headers["X-Peer"] = peer
        response.headers["Cache-Control"] = "no-store"
        return response

    async def host(self, ws):
        previous = self.control
        self.control = ws
        logging.info("Desktop connected")
        try:
            if previous is not None:
                await asyncio.gather(previous.close(4001, "Replaced"), self.disconnect())
            async for _ in ws:
                await ws.close(1008, "Unexpected control frame")
        finally:
            if self.control is ws:
                self.control = None
                await self.disconnect()
                logging.info("Desktop offline")

    async def phone(self, ws):
        channel = str(uuid.uuid4())
        peer = asyncio.get_running_loop().create_future()
        self.pending[channel] = peer
        self.phones.add(ws)
        try:
            await self.control.send(channel)
            data = await asyncio.wait_for(peer, 10)
            try:
                await ws.send("ready")
                logging.info("Mobile stream paired")
                await asyncio.gather(copy_frames(ws, data), copy_frames(data, ws))
            finally:
                await data.close()
                logging.info("Mobile stream closed (phone=%s desktop=%s)",
                             ws.protocol.close_code, data.protocol.close_code)
        finally:
            self.pending.pop(channel, None)
            self.phones.discard(ws)


class Relay:
    def __init__(self, key):
        if not KEY.fullmatch(key):
            raise ValueError("Invalid relay key")
        self.key = key
        self.invite = hmac.digest(key.encode(), b"codexremote/relay/register/v1", hashlib.sha256).hex()
        self.rooms = {}

    async def request(self, ws, request):
        if request.path not in ("/p2p/phone", "/p2p/host"):
            return self.authorize(ws, request)
        auth = request.headers.get_all("Authorization")
        if len(auth) != 1 or not re.fullmatch(r"Bearer [0-9a-f]{64}", auth[0]):
            return ws.respond(403, "Unavailable")
        role = request.path.rsplit("/", 1)[1]
        room = self.room(auth[0][7:], role == "phone")
        if not room or not room.control:
            return ws.respond(403, "Unavailable")
        return await room.meet(ws, request, role)

    def room(self, credential, phone):
        if phone:
            return next((r for r in self.rooms.values() if r.visitor and
                         hmac.compare_digest(credential, r.visitor)), None)
        return self.rooms.get(credential)

    def authorize(self, ws, request):
        path = request.path
        if path not in ("/host", "/phone") and not re.fullmatch(r"/data/[0-9a-f-]{36}", path):
            return ws.respond(404, "Not found")
        auth = request.headers.get_all("Authorization")
        if len(auth) != 1 or not re.fullmatch(r"Bearer [0-9a-f]{64}", auth[0]):
            return ws.respond(403, "Unavailable")
        credential = auth[0][7:]
        room = self.room(credential, path == "/phone")
        if path == "/host":
            # Existing installations keep their original host credential.
            if not hmac.compare_digest(credential, self.key):
                invite = request.headers.get_all("X-Invite")
                if len(invite) != 1 or not hmac.compare_digest(invite[0].encode(), self.invite.encode()):
                    return ws.respond(403, "Unavailable")
                if room is None and len(self.rooms) >= MAX_DESKTOPS:
                    return ws.respond(429, "Busy")
            visitor = request.headers.get_all("X-Visitor")
            if len(visitor) != 1 or not KEY.fullmatch(visitor[0]):
                return ws.respond(400, "Invalid ticket")
            if visitor[0] in (credential, self.invite, self.key) or credential == self.invite:
                return ws.respond(400, "Invalid ticket")
            if any(other is not room and other.visitor == visitor[0] for other in self.rooms.values()):
                return ws.respond(409, "Conflicting ticket")
            ws.host_key = credential
        elif room is None:
            return ws.respond(403, "Unavailable")
        if path == "/phone" and len(room.phones) >= 24:
            return ws.respond(429, "Busy")
        if path.startswith("/data/") and path[6:] not in room.pending:
            return ws.respond(409, "Expired")
        ws.room = room
        ws.desktop = room.control if room else None

    async def handle(self, ws):
        path = ws.request.path
        room = ws.room
        desktop = ws.desktop
        # A pending upgrade must not follow a replacement desktop or a moved ticket.
        if self.authorize(ws, ws.request) is not None or room is not ws.room or desktop is not ws.desktop:
            await ws.close(4002, "Host changed")
            return
        try:
            if path == "/host":
                if room is None:
                    room = self.rooms[ws.host_key] = Room()
                try:
                    await room.host(ws)
                finally:
                    if room.control is None and self.rooms.get(ws.host_key) is room:
                        del self.rooms[ws.host_key]
            elif path == "/phone":
                await room.phone(ws)
            else:
                peer = room.pending.pop(path[6:], None)
                if peer is None or peer.done():
                    await ws.close(4002, "Expired")
                    return
                peer.set_result(ws)
                await ws.wait_closed()
        except (ConnectionClosed, TimeoutError):
            await ws.close(4002, "Peer unavailable")


async def main():
    key = Path(os.environ["CREDENTIALS_DIRECTORY"], "host.key").read_text().strip()
    relay = Relay(key)
    async with serve(relay.handle, "127.0.0.1", 47657, process_request=relay.request,
                     compression=None, max_size=65536, max_queue=4, close_timeout=3,
                     ping_interval=25, ping_timeout=45, server_header=None) as server:
        await server.serve_forever()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    logging.getLogger("websockets").setLevel(logging.WARNING)
    asyncio.run(main())
