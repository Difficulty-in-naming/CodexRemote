"""Read-only integration check on a computer with an existing local Codex history."""
import asyncio
import base64
import json
import os
import queue
import ssl
import sys
import tempfile
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent / "host"))
import desktop
from desktop import Bridge, identity
from history import document_links, read_document
from server import line
import updates


def documents(tmp):
    cwd = str(tmp)
    file = tmp / "列表.txt"
    file.write_text("清单", encoding="utf-8-sig")
    link = f"[查看精简列表]({file.as_posix()})"
    assert document_links("文档 " + link, 8) == "文档 [查看精简列表](#doc-8-3)"
    assert read_document(cwd, "/"+file.as_posix().lstrip("/")) == dict(name=file.name, text="清单")
    assert read_document(cwd, file.as_uri())["text"] == "清单"
    for bad in ("../列表.txt", "%2E%2E/列表.txt", "//server/private.txt", "a.txt:alt.txt",
                ".hidden/file.md", "pairing.bin", str(tmp.parent/"secret.md")):
        try:
            read_document(cwd, bad)
        except ValueError:
            continue
        raise AssertionError(bad)


async def handover(tmp, bridge, tls, client, port, old):
    # Exercise the real listener switch on loopback without creating a Tk window.
    win = desktop.Window.__new__(desktop.Window)
    win.bridge, win.token, win.ctx = bridge, bridge.token, tls
    win.store, win.address_file = tmp, tmp/"address.txt"
    win.messages, win.listener = queue.Queue(), None
    previous, desktop.PORT = desktop.PORT, port
    try:
        launch = asyncio.create_task(win.bind("127.0.0.1", True))
        assert "就绪" in await asyncio.to_thread(win.messages.get, True, 3)
        r,w = await asyncio.open_connection("127.0.0.1",port+1,ssl=client,server_hostname="Codex Remote",limit=8*1024*1024)
        w.write(line(dict(token=bridge.token)))
        assert json.loads(await r.readline())["type"] == "list"
        old.close()
        await asyncio.wait_for(launch, 5)
        assert win.listener.sockets[0].getsockname()[1] == port
        w.write(line({"op":"open","id":"invalid"}))
        assert json.loads(await r.readline())["type"] == "error"
        w.close()
        await w.wait_closed()
    finally:
        desktop.PORT = previous
        if win.listener:
            win.listener.close()
    print("OK: temporary port retired; original port reclaimed; authenticated session survived")


async def check(tmp):
    tls, fingerprint, token = identity(tmp)
    assert identity(tmp)[1:] == (fingerprint, token)
    if os.name == "posix":
        assert (tmp / "pairing.bin").stat().st_mode & 0o077 == 0
    home = Path(os.environ.get("CODEX_HOME", Path.home()/".codex"))
    bridge = Bridge(home, token, lambda msg: None)
    await bridge.codex.connect()
    result = await bridge.codex.call("thread/list", limit=5, sortKey="updated_at",useStateDbOnly=True)
    assert "data" in result
    srv = await asyncio.start_server(bridge.accept,"127.0.0.1",0,ssl=tls)
    port = srv.sockets[0].getsockname()[1]
    async with srv:
        pem = await asyncio.to_thread(ssl.get_server_certificate,("127.0.0.1",port))
        client = ssl.create_default_context(cadata=pem)
        for attempt in ["invalid",token]:
            r,w = await asyncio.open_connection("127.0.0.1",port,ssl=client,server_hostname="Codex Remote",limit=8*1024*1024)
            w.write(line(dict(token=attempt)))
            first = json.loads(await r.readline())
            if attempt!="invalid":
                assert first["type"]=="list"
                rows=first["rows"]
                assert len(rows) and len({v["id"] for v in rows})==len(rows)
                print("Chats",len(rows),"groups",len(set(row["project"] for row in rows)))
                tid=next(v["id"] for v in rows if v["status"]=="completed")
                w.write(line({"op":"open","id":tid}))
                page=json.loads(await r.readline())
                assert page["type"]=="page" and page["turns"]
                for t in page["turns"]:
                    assert set(t)==set("id seq user steps answer status ms start".split())
                    for step in t["steps"]:
                        assert not set(step)-{"cmd","info","label","text","message"}
                print("History",len(page["turns"]))
                stats=json.loads(await r.readline())
                assert stats["type"]=="usage" and stats["id"]==tid
                assert set(stats)<=set("type id tps hit usd partial remaining".split())
                assert first["modelPicker"]
                w.write(line(dict(op="models",id=tid)))
                menu=json.loads(await r.readline())
                assert menu["type"]=="models" and menu["choices"]
                assert all({"id","name","levels","auto","default"}==set(m) for m in menu["choices"])
                print("Model choices:",len(menu["choices"]))
                if any(updates.RELEASES.glob("CodexRemote-*-preview.apk")):
                    w.write(line(dict(op="checkUpdate")))
                    check=json.loads(await r.readline())
                    assert check["type"]=="update" and "apk" not in check
                    w.write(line(dict(op="downloadUpdate", version=check["version"])))
                    packet=json.loads(await r.readline())
                    apk=updates.RELEASES / f"CodexRemote-{check['version']}-preview.apk"
                    assert base64.b64decode(packet["apk"])==apk.read_bytes()
                    print("TLS update:",check["version"],apk.stat().st_size)
                w.write(line({"op":"send","id":"not-a-real-id","text":"reject"}))
                assert json.loads(await r.readline())["type"]=="error"
            else:
                assert first["type"]=="denied"
            w.close()
            await w.wait_closed()
        await handover(tmp, bridge, tls, client, port, srv)
    await bridge.codex.close()
    print("OK: TLS, pairing, local CLI, thread list, message history and invalid ID rejection")


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as d:
        documents(Path(d))
        asyncio.run(asyncio.wait_for(check(Path(d)),20))
