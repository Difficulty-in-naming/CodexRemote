"""Read-only integration check on a computer with an existing local Codex history."""
import asyncio
import base64
import json
import hashlib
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
from server import line, tail_delta, HEARTBEAT
import server
from unittest.mock import patch
import updates
from media import prepare
from PIL import Image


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


def attachments(tmp):
    photo = tmp / "示例 (1).png"
    photo.write_bytes((Path(__file__).parent/"docs/list.png").read_bytes())
    text = f"图 ![预览]({photo.as_uri()}) [清单](列表.txt) [录像](a.mp4) ![远程](https://example.org/b.png)"
    item = dict(type="agentMessage", text=text)
    result = document_links(text, 42, media=True)
    assert "#image-42-2" in result and f"#video-42-{text.index('[录像]')}" in result
    assert f"#doc-42-{text.index('[清单]')}" in result and "https://example.org/b.png" in result
    assert "#image" not in document_links(text, 42)
    stream, size, ext = prepare(tmp, "chat", tmp, "#image-42-2", item, True)
    with stream, Image.open(stream) as thumb:
        assert max(thumb.size) <= 720 and size > 0 and thumb.format.lower() == ext
        thumb.load()
    for key, raw in (("#video-42-2",text), ("#image-42-0",text),
                     ("#image-42-0","![x](../other.png)"), ("#image-42-0","![x](//server/x.png)")):
        try:
            prepare(tmp, "chat", tmp, key, dict(item, text=raw), False)
        except ValueError:
            continue
        raise AssertionError(key)
    print("OK: mixed media offsets, thumbnail decoding and local access boundaries")


async def handover(tmp, bridge, tls, client, port, old):
    # Exercise the real listener switch on loopback without creating a Tk window.
    win = desktop.Window.__new__(desktop.Window)
    win.bridge, win.token, win.ctx = bridge, bridge.token, tls
    win.pin = bridge.pin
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


async def compact_sync(port, client, bridge):
    async def connect(since=0):
        r, w = await asyncio.open_connection("127.0.0.1", port, ssl=client,
                                              server_hostname="Codex Remote", limit=8*1024*1024)
        w.write(line(dict(token=bridge.token, compact=True, since=since)))
        assert json.loads(await r.readline()) == dict(type="ready", compact=True)
        return r, w

    async def read(kind):
        msg = json.loads(await asyncio.wait_for(r.readline(), 3))
        assert msg["type"] == kind, (msg["type"], kind)
        return msg

    assert HEARTBEAT == 300
    # Accelerate just this connection's idle timer.
    with patch.object(server, "HEARTBEAT", .15):
        r, w = await connect()
        assert await read("ping") == dict(type="ping")
    w.close()
    await w.wait_closed()
    r, w = await connect()
    try:
        # Drive this test bridge's in-memory projection, never change local history.
        bridge.last = float("inf")
        row = next(v for v in bridge.chats.values() if v["status"]=="completed")
        tid = row["id"]
        def change(**fields):
            bridge.chats = {**bridge.chats, tid:dict(row, **fields)}
        change(status="inProgress")
        bridge.codex.preview[tid] = {"text":"开头"*1000}
        w.write(line(dict(op="open", id=tid)))
        await read("list")
        page = await read("page")
        await read("usage")
        bridge.codex.preview[tid]["text"] += "新片段🧩"
        w.write(line(dict(op="follow", id=tid, enabled=True)))
        delta = await read("delta")
        assert delta == dict(type="delta", id=tid, turn=row["turn"], base=page["revision"], liveAppend="新片段🧩")
        change(status="inProgress",name="仅改标题")
        w.write(line(dict(op="follow", id=tid, enabled=False)))
        assert (await read("rows"))["rows"] == [bridge.chats[tid]]
        bridge.codex.preview[tid]["text"] += "翻历史时不发"
        w.write(line(dict(op="open", id="", suspend=True)))
        # An invalid id is a barrier: no progress, usage or list packet may precede the reply.
        w.write(line(dict(op="open", id="invalid")))
        await read("error")
        bridge.codex.approvals[tid] = dict(key=5, reason="私密", detail="命令")
        change(status="inProgress", name="已改名")
        w.write(line(dict(op="follow", id=tid, enabled=True)))
        event = await read("approval")
        assert event["key"] == 5 and "reason" not in event and "detail" not in event
        bridge.codex.approvals.clear()
        bridge.codex.preview.clear()
        change(status="completed", unread=True, desktopRead=False)
        w.write(line(dict(op="open", id="", suspend=True)))
        event = await read("completed")
        assert event["id"] == tid and event["turn"] == row["turn"] and "rows" not in event
        assert not event["desktopRead"]
        # sync=True bypasses the cached rows. Supply a new receipt at the database boundary.
        refreshed = {**bridge.chats, tid:dict(row, unread=False, desktopRead=True)}
        with patch.object(bridge.db, "catalog", return_value=refreshed) as catalog:
            w.write(line(dict(op="open", id=tid, sync=True)))
            resumed = await read("list")
            catalog.assert_called_once_with(bridge.codex.running)
        bridge.last = float("inf")
        assert next(v for v in resumed["rows"] if v["id"] == tid)["desktopRead"]
        assert (await read("page"))["revision"] > page["revision"]
        await read("usage")
        # A receipt-only change must reach the list without replaying the completion or page.
        for unread in (True, False):
            change(unread=unread, desktopRead=not unread)
            w.write(line(dict(op="follow", id=tid, enabled=False)))
            assert (await read("rows"))["rows"] == [bridge.chats[tid]]
        print("Compact TLS: %d-byte delta, %d-byte completion, suspended list, approval, resume and idle ping"
              % (len(line(delta)), len(line(event))))
    finally:
        bridge.last = 0
        w.close()
        await w.wait_closed()
    old = dict(turn=dict(steps=[1,2], answer="原文"), live=dict(text="长文本"))
    new = dict(turn=dict(steps=[1,3], answer="原文后缀"), live=dict(text="改写"))
    assert tail_delta(old,new) == dict(answerAppend="后缀",stepsFrom=1,steps=[3],live=new["live"])


async def ip_pair(port, client, bridge):
    original = bridge.status
    events = asyncio.Queue()
    bridge.status = events.put_nowait
    try:
        for mode in ("deny", "mismatch", "cancel", "phone-first", "computer-first"):
            bridge.next_pair = 0
            r, w = await asyncio.open_connection("127.0.0.1", port, ssl=client, server_hostname="Codex Remote")
            w.write(line(dict(op="pair")))
            first = json.loads(await r.readline())
            assert set(first) == {"type","nonce"} and first["type"] == "verify"
            cert = w.get_extra_info("ssl_object").getpeercert(binary_form=True)
            pin = base64.urlsafe_b64encode(hashlib.sha256(cert).digest()).decode().rstrip("=")
            code = hashlib.sha256((pin+":"+first["nonce"]).encode()).hexdigest()[:12].upper()
            kind, ip, match, prompt = await events.get()
            assert (kind,ip,match) == ("pair","127.0.0.1",code)
            if mode == "deny":
                prompt.set_result(False)
            elif mode == "cancel":
                w.close()
            else:
                if mode != "phone-first":
                    prompt.set_result(True)
                if mode == "computer-first":
                    await asyncio.sleep(0)
                    assert not r._buffer and not r.at_eof()
                w.write(line(dict(op="confirm", code="wrong" if mode=="mismatch" else code)))
                if mode == "phone-first":
                    await w.drain()
                    await asyncio.sleep(0)
                    assert not r._buffer and not r.at_eof()
                    prompt.set_result(True)
            if mode.endswith("-first"):
                assert json.loads(await r.readline()) == dict(type="paired",token=bridge.token)
            elif mode != "cancel":
                assert not await r.read()
            assert await events.get() == ("dismiss",prompt)
            w.close()
            await w.wait_closed()
        print("OK: TLS IP pairing, both approval orders, denial, cancellation and mismatch")
    finally:
        bridge.status = original


async def check(tmp):
    tls, fingerprint, token = identity(tmp)
    assert identity(tmp)[1:] == (fingerprint, token)
    if os.name == "posix":
        assert (tmp / "pairing.bin").stat().st_mode & 0o077 == 0
    home = Path(os.environ.get("CODEX_HOME", Path.home()/".codex"))
    bridge = Bridge(home, token, lambda msg: None)
    bridge.pin = fingerprint
    # A previous receipt cannot clear a later turn when the history and state DBs update separately.
    tid = next(iter(bridge.chats))
    assert not bridge.db.catalog({tid:"a-new-turn"})[tid]["desktopRead"]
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
                assert first["modelPicker"] and first["predictions"]
                w.write(line(dict(op="models",id=tid)))
                menu=json.loads(await r.readline())
                assert menu["type"]=="models" and menu["choices"]
                assert all({"id","name","levels","auto","default"}==set(m) for m in menu["choices"])
                print("Model choices:",len(menu["choices"]))
                w.write(line(dict(op="predict",id=tid,turn=page["turns"][-1]["id"],model="not-a-model")))
                rejected=json.loads(await r.readline())
                assert rejected["type"]=="error" and rejected["op"]=="predict"
                if any(updates.RELEASES.glob("CodexRemote-*-preview.apk")):
                    w.write(line(dict(op="checkUpdate")))
                    check=json.loads(await r.readline())
                    assert check["type"]=="update" and "apk" not in check
                    w.write(line(dict(op="downloadUpdate", version=check["version"])))
                    packet=json.loads(await r.readline())
                    apk=updates.RELEASES / f"CodexRemote-{check['version']}-preview.apk"
                    assert base64.b64decode(packet["apk"])==apk.read_bytes()
                    print("TLS update:",check["version"],apk.stat().st_size)
                w.write(line(dict(op="open",id="",suspend=True)))
                w.write(line(dict(op="open",id=tid)))
                assert json.loads(await r.readline())["type"]=="page"
                assert json.loads(await r.readline())["type"]=="usage"
                w.write(line({"op":"send","id":"not-a-real-id","text":"reject"}))
                assert json.loads(await r.readline())["type"]=="error"
            else:
                assert first["type"]=="denied"
            w.close()
            await w.wait_closed()
        await ip_pair(port, client, bridge)
        await compact_sync(port, client, bridge)
        await handover(tmp, bridge, tls, client, port, srv)
    await bridge.codex.close()
    print("OK: TLS, pairing, local CLI, thread list, message history and invalid ID rejection")


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as d:
        documents(Path(d))
        attachments(Path(d))
        asyncio.run(asyncio.wait_for(check(Path(d)),20))
