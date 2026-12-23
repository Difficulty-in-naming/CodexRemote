"""Local workerd integration: real pinned TLS over paired sockets, no account access."""
import asyncio
import json
import os
import secrets
import ssl
import sys
import tempfile
from pathlib import Path

from websockets.asyncio.client import connect
from websockets.exceptions import InvalidStatus

sys.path.insert(0, str(Path(__file__).parent / "host"))
from desktop import identity
from relay import Relay, configuration
from server import Bridge, line
from updates import update_package


def deployment(tmp):
    import runpy
    import contextlib
    import io
    from unittest.mock import patch
    deploy = runpy.run_path("relay/deploy.py")["deploy"]
    seen = []
    def cli(command, *args):
        if command == "whoami":
            return '{"loggedIn":true}'
        assert command == "deploy"
        secret = Path(args[args.index("--secrets-file")+1])
        seen.append((args[1], json.loads(secret.read_text())["HOST_KEY"]))
        return "  https://" + args[1] + ".sample.workers.dev"
    with patch.dict(deploy.__globals__, wrangler=cli), contextlib.redirect_stdout(io.StringIO()):
        deploy(tmp)
        deploy(tmp)
    data = configuration(tmp)
    assert seen[0] == seen[1] == (data["url"].split("//")[1].split(".")[0], data["key"])
    assert not list(tmp.glob("*/secrets.json"))


async def check(tmp):
    address = "ws://127.0.0.1:18978"
    key = Path("relay/.dev.vars.test").read_text().strip().split("=",1)[1]
    tls, pin, token = identity(tmp)
    bridge = Bridge(Path(os.environ.get("CODEX_HOME",Path.home()/".codex")),token,lambda _:None)
    bridge.pin = pin
    ready = asyncio.Event()
    link = Relay(bridge,tls,dict(url=address,key=key),lambda status: ready.set() if status=="云中继就绪" else None)
    bridge.routes = dict(direct=["192.168.1.20"],url=address,ticket=link.visitor)
    task = asyncio.create_task(link.run())
    await asyncio.wait_for(ready.wait(), 6)
    try:
        for path in ("/host","/phone"):
            try:
                async with connect(address+path, additional_headers={"Authorization":"Bearer "+secrets.token_hex(32)}):
                    raise AssertionError("invalid ticket accepted")
            except InvalidStatus as e:
                assert e.response.status_code == 403

        async def forward(r,w):
            async with connect(address+"/phone",additional_headers={"Authorization":"Bearer "+link.visitor}) as ws:
                assert await ws.recv()=="ready"
                async def send():
                    while buf:=await r.read(65536):
                        await ws.send(buf)
                    await ws.close()
                pump=asyncio.create_task(send())
                try:
                    async for buf in ws:
                        assert isinstance(buf,bytes)
                        w.write(buf)
                        await w.drain()
                finally:
                    pump.cancel()
                    w.close()

        async with await asyncio.start_server(forward,"127.0.0.1",0) as local:
            port=local.sockets[0].getsockname()[1]
            cert=await asyncio.to_thread(ssl.get_server_certificate,("127.0.0.1",port))
            client=ssl.create_default_context(cadata=cert)
            async def session(hello):
                r,w=await asyncio.open_connection("127.0.0.1",port,ssl=client,server_hostname="Codex Remote",
                                                  limit=8*1024*1024)
                w.write(line(hello))
                return r,w
            r,w=await session(dict(op="pair"))
            assert json.loads(await r.readline())["type"]=="denied"
            w.close()
            r,w=await session(dict(token=token,compact=True,routes=True))
            assert json.loads(await r.readline())["routes"]
            assert json.loads(await r.readline())==dict(type="routes",**bridge.routes)
            w.write(line(dict(op="open",id="",sync=True)))
            assert json.loads(await r.readline())["type"]=="list"
            version=update_package(dict(op="checkUpdate"))["version"]
            w.write(line(dict(op="downloadUpdate",version=version)))
            update=json.loads(await r.readline())
            assert update["type"]=="update" and len(update["apk"])>65536
            w.close()
            await w.wait_closed()
            old_ticket = link.visitor
            bridge.token = secrets.token_urlsafe(32)
            rotated = Relay(bridge,tls,dict(url=address,key=key),lambda _:None)
            assert rotated.visitor != old_ticket
            print("OK: private configuration, authorization, pairing denied, TLS, routes, list and large transfer")
    finally:
        task.cancel()
        await asyncio.gather(task,return_exceptions=True)

if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as folder:
        deployment(Path(folder))
        asyncio.run(asyncio.wait_for(check(Path(folder)),25))
