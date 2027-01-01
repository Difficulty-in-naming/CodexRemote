"""Read-only integration check on a computer with an existing local Codex history."""
import asyncio
import base64
import json
import hashlib
import os
import queue
import socket
import sqlite3
import ssl
import sys
import tempfile
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent / "host"))
import desktop
import relay
from desktop import Bridge, identity
from history import History, changed_files, delegation, document_links, file_order, net_changes, read_document, timeline
from server import line, tail_delta, HEARTBEAT
import server
from unittest.mock import patch
import updates
from media import inspected_image, prepare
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


def conversation():
    db = History.__new__(History)
    db.history = db.state = sqlite3.connect(":memory:")
    db.history.row_factory = sqlite3.Row
    db.history.executescript("""
        CREATE TABLE threads(id,rollout_path);
        CREATE TABLE thread_turns(thread_id,turn_id,rollout_ordinal,status,duration_ms,started_at,
                                  final_agent_item_id,error_json,rollout_byte_offset,completed_at);
        INSERT INTO thread_turns VALUES('chat','turn',1,'completed',1000,1,'last',NULL,NULL,2);
        CREATE TABLE thread_items(thread_id,turn_id,rollout_ordinal,item_type,item_id,item_json);
    """)
    child = "01234567-89ab-cdef-0123-456789abcdef"
    db.visible = {child}
    answer = '结论。\ue200cite\ue202turn1search2\ue201\n\n| 操作 | [键盘](keys.png) |\n\n::created-thread{threadId="'+child+'"}'
    note = dict(type="functionCallOutput", namespace="codex_app", name="send_message_to_thread",
                kind="delegation", isSteer=True, output="<codex_delegation><source_thread_id>"+child+
                "</source_thread_id><input>已收到 A &amp; B</input></codex_delegation>")
    edit = dict(type="fileChange", status="completed", changes=[
        dict(path="src/test.cs",kind=dict(type="update"),diff="@@\n-old\n+new")])
    items = [
        dict(type="agentMessage",phase="final_answer",text="进度"),
        dict(note,isSteer=False), note, edit, edit,
        dict(type="agentMessage",phase="final_answer",text=answer,id="last"),
    ]
    for n,item in enumerate(items,2):
        db.history.execute("INSERT INTO thread_items VALUES('chat','turn',?,?,?,?)",
                           (n,item["type"],item.get("id",str(n)),json.dumps(item)))
    turn = db.page("chat",media=True)["turns"][0]
    assert turn["answer"] == f"结论。\n\n| 操作 | [键盘](#image-7-{answer.index('[键盘]')}) |"
    assert turn["steps"][:2] == [dict(text="进度"),dict(source=child,message="已收到 A & B")]
    assert turn["files"] == [dict(name="test.cs",folder="src",kind="update",added=2,removed=2)]
    assert turn["threads"] == [dict(id=child,preview="")]
    for seq,text in [(1,"**初版**"), (3,"另一项任务")]:
        db.history.execute("INSERT INTO thread_turns VALUES(?,?,?,'completed',1000,?,'reply',NULL,NULL,?)",
                           (child,str(seq),seq,seq,seq))
        db.history.execute("INSERT INTO thread_items VALUES(?,?,?,'agentMessage','reply',?)",
                           (child,str(seq),seq,json.dumps(dict(text=text))))
    assert db.related(child,2)["preview"] == "初版"
    quoted = dict(note, output=note["output"].replace("已收到 A &amp; B", "看 $env:SourcePath/abc"))
    message = delegation(quoted)
    assert message["message"] == "看 $env:SourcePath/abc"
    assert message["segments"] == [dict(text="看 "), dict(mention="Env: Sourcepath"), dict(text="/abc")]
    mixed = delegation(dict(note, output=note["output"].replace("已收到 A &amp; B", "看 `$env:Path` 和 $env:Path")))
    assert mixed["segments"] == [dict(text="看 "), dict(code="$env:Path"), dict(text=" 和 "), dict(mention="Env: Path")]
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',8,'reasoning','8',?)",
                       (json.dumps(dict(summary=["**Rendering table**"])),))
    assert db.headline("chat", "turn", 7) == "Rendering table"
    assert db.headline("chat", "turn", 8) is None
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',9,'reasoning','9',?)",
                       (json.dumps(dict(summary=["**Title**\nExtra text"])),))
    assert db.headline("chat", "turn", 7) is None
    db.history.executescript("""
        ALTER TABLE thread_items ADD COLUMN created_at_ms INTEGER;
        UPDATE thread_items SET created_at_ms = 100*rollout_ordinal;
        UPDATE thread_turns SET status = 'inProgress';
    """)
    commands = {"first":("turn",230), "second":("turn",260), "other":("old",250)}
    live = db.page("chat",media=True,commands=commands)["turns"][0]["steps"]
    assert live[2]["summary"] == "正在执行 2 条命令" and live[3]["source"] == child
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',10,'commandExecution','first',?,230)",
                       (json.dumps(dict(type="commandExecution",exitCode=0)),))
    live = db.page("chat",media=True,commands=commands)["turns"][0]["steps"]
    assert live[2]["summary"] == "正在执行 2 条命令" and live[1]["info"] == "退出码 0"
    assert sum(bool(s.get("running")) for s in live) == 1
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',11,'contextCompaction','compact',?,270)",
                       (json.dumps(dict(type="contextCompaction")),))
    live = db.page("chat",media=True,commands=commands)["turns"][0]["steps"]
    assert live[1]["label"] == "上下文已自动压缩" and live[3]["summary"] == "正在执行 2 条命令"
    read = dict(type="commandExecution", commandActions=[dict(type="read", path="private/test.txt", name="test.txt")])
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',12,'commandExecution','reader',?,235)",
                       (json.dumps(read),))
    live = db.page("chat",media=True)["turns"][0]["steps"]
    assert live[2]["summary"] == "已读取一个文件已运行一条命令"
    assert live[2]["info"] == "test.txt" and "reads" not in live[2]
    failure = dict(type="commandExecution", status="failed", exitCode=1, durationMs=59000)
    db.history.execute("INSERT INTO thread_items VALUES('chat','turn',13,'commandExecution','failed',?,1400)",
                       (json.dumps(failure),))
    last = db.page("chat",media=True)["turns"][0]["steps"][-1]
    assert last["summary"] == "命令执行未成功" and last["info"] == "退出码 1"
    with tempfile.TemporaryDirectory() as work:
        path = Path(work)/"events.jsonl"
        db.sessions = {}
        db.state.execute("INSERT INTO threads VALUES('chat',?)", (str(path),))
        db.history.execute("UPDATE thread_turns SET rollout_byte_offset=0 WHERE thread_id='chat'")

        def status(role, value):
            content = [dict(type="input_text", text=f"<command_sessions>{value}</command_sessions>")]
            return line(dict(type="response_item", timestamp="1970-01-01T00:00:00.260Z",
                             payload=dict(type="message", role=role, content=content)))

        stopped = status("developer", "none")
        path.write_bytes(status("developer", "running 42 | exited; poll to collect 29")
                         + status("user", "running 42 43") + stopped[:-1])
        live = db.page("chat",media=True)["turns"][0]["steps"]
        assert live[1]["label"] == "上下文已自动压缩" and live[4]["summary"] == "正在执行 2 条命令"
        assert sum(bool(s.get("running")) for s in live) == 1
        assert not any("command_sessions" in str(s) or "42" in str(s) for s in live)
        assert not any(s.get("running") for s in db.page("chat",media=True,commands={})["turns"][0]["steps"])
        complete = dict(type="commandExecution", processId="42", durationMs=80, exitCode=0)
        db.history.execute("INSERT INTO thread_items VALUES('chat','turn',14,'commandExecution','done',?,250)",
                           (json.dumps(complete),))
        assert not any(s.get("running") for s in db.page("chat",media=True)["turns"][0]["steps"])
        with path.open("ab") as log:
            log.write(b"\n")
        db.page("chat",media=True)
        sessions = db.sessions["chat"]
        assert not sessions.active
        started = dict(type="custom_tool_call_output", output="Script running with cell ID c:9\n")
        waited = dict(type="function_call", name="wait", arguments=json.dumps(dict(cell_id="c:9")))
        with path.open("ab") as log:
            log.write(line(dict(type="response_item", timestamp="1970-01-01T00:00:00.225Z", payload=started)))
        assert not sessions.read(path)
        with path.open("ab") as log:
            log.write(line(dict(type="response_item", timestamp="1970-01-01T00:00:00.255Z", payload=waited)))
            log.write(status("developer", "running 17 (in use)"))
        assert sessions.read(path) == {"17": 225}
        assert not sessions.cells
    db.history.close()


def progress(tmp):
    pending = timeline([(10, 10, dict(label="正在运行命令", cmd=1, running=True))])
    assert pending[0]["summary"] == "正在执行 1 条命令"
    mixed = timeline([(10, 10, dict(label="已运行命令", cmd=1)), (20, 20, dict(label="已读取聊天"))])
    assert mixed[-1]["summary"] == "已运行一条命令 已读取聊天"
    events = [
        (20, 20, dict(text="进度", at=20)),
        (10, 30, dict(label="已运行命令", cmd=1)),
        (35, 35, dict(label="上下文已自动压缩")),
        (36, 36, dict(label="已运行命令", cmd=1)),
        (37, 37, dict(message="补充")),
        (38, 38, dict(label="编辑", paths=["folder/file"])),
        (39, 39, dict(label="编辑", paths=["folder/file"])),
        (40, 40, dict(label="已运行命令", cmd=1)),
        (41, 41, dict(label="搜索网页")),
        (42, 42, dict(view="#image-2-v")),
        (43, 43, dict(view="#image-3-v")),
    ]
    steps = timeline(events)
    assert steps[0]["text"] == "进度" and steps[1]["summary"] == "已运行命令"
    assert steps[2]["message"] == "补充" and steps[3]["label"] == "上下文已自动压缩"
    assert steps[-2]["summary"] == "已编辑一个文件已运行 2 条命令已搜索网页"
    assert steps[-1]["gallery"] == ["#image-2-v", "#image-3-v"]
    assert all("paths" not in step for step in steps)

    log = tmp/"layout.jsonl"
    data = [dict(type="input_image", image_url="data:image/png;base64,"+base64.b64encode(x).decode())
            for x in (b"one", b"two")]
    records = [
        dict(type="custom_tool_call", name="exec", call_id="tool"),
        dict(type="item_completed", turn_id="turn", item=dict(type="ImageView", id="first")),
        dict(type="item_completed", turn_id="turn", item=dict(type="ImageView", id="second")),
        dict(type="custom_tool_call_output", call_id="tool", output=data),
        dict(type="item_completed", turn_id="turn",
             item=dict(type="FileChange", id="patch", changes={"b/file":{}, "a/file":{}})),
    ]
    log.write_bytes(b"".join(line(dict(payload=r)) for r in records))
    views = ((2, "first"), (3, "second"))
    assert inspected_image(log, 1, 0, "turn", views, 3).read() == b"two"
    for turn, selection in (("other", views), ("turn", views[:1])):
        try:
            inspected_image(log, 1, 0, turn, selection, 2)
        except ValueError:
            continue
        raise AssertionError("unmatched image batch")
    order = file_order(log, 0, "turn", 1, ((5, "patch"),))
    changes = [dict(path=folder+"/file", kind=dict(type="add"), diff="x") for folder in ("a","b")]
    assert [f["folder"] for f in changed_files([(5, "patch", changes)], order)] == ["b","a"]
    modified = dict(path="a/file", kind=dict(type="update"), diff="@@ -1 +1 @@\n-x\n+y")
    patches = [(5, "patch", changes), (6, "update", [modified])]
    files = changed_files(patches, order)
    assert files[1]["kind"] == "add" and files[1]["added"] == 2 and files[1]["removed"] == 1
    assert net_changes(patches, files) == dict(added=2, removed=0)
    # An outside edit changed one file's context. Only the other file can still be merged.
    conflict = dict(modified, diff="@@ -1 +1,2 @@\n outside edit\n+z")
    patches.append((7, "later", [conflict, dict(modified, path="b/file")]))
    assert net_changes(patches, changed_files(patches, order)) == dict(added=4, removed=1)


def attachments(tmp):
    photo = tmp / "示例 (1).png"
    photo.write_bytes((Path(__file__).parent/"docs/list.png").read_bytes())
    text = f"图 ![预览]({photo.as_uri()}) [清单](列表.txt) [录像](a.mp4) ![远程](https://example.org/b.png)"
    item = dict(type="agentMessage", text=text)
    result = document_links(text, 42, media=True)
    assert "#image-42-2" in result and f"#video-42-{text.index('[录像]')}" in result
    assert f"#doc-42-{text.index('[清单]')}" in result and "https://example.org/b.png" in result
    assert "#image" not in document_links(text, 42)
    assert document_links("见[图](a.png)中。", 5, True) == "见[图](#image-5-1)中。"
    assert document_links("见[图](a.png)中。", 5, True, inline_media=False) == "见\n\n![图](#image-5-1)\n\n中。"
    assert document_links("[图](a.png)所示", 5, True) == "[图](#image-5-0)所示"
    assert document_links("[图](a.png)", 5, True).strip() == "![图](#image-5-0)"
    assert "\n\n![预览](#image-42-2)\n\n" in result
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
    download = tmp / "测试 (1).apk"
    download.write_bytes(b"package")
    links = f"[GitHub](https://github.com/demo/README.md) · [下载]({download.as_posix()})"
    key = f"#file-55-{links.index('[下载]')}"
    assert document_links(links, 55, True) == f"[GitHub](https://github.com/demo/README.md) · [下载]({key})"
    stream, length, suffix = prepare(tmp, "chat", tmp, key, dict(type="agentMessage", text=links), False)
    with stream:
        assert suffix == "apk" and length == 7 and stream.read() == b"package"
    for path in ("../secret.apk", "https://example.org/app.apk", "pairing.bin", "report.md"):
        try:
            prepare(tmp, "chat", tmp, "#file-55-0", dict(type="agentMessage", text=f"[下载]({path})"), False)
        except ValueError:
            continue
        raise AssertionError(path)
    print("OK: mixed media offsets, thumbnail decoding and local file boundaries")


async def peer_session(bridge, tls, client):
    # Isolate the NAT mapping from the real outbound TCP, pinned TLS and chat protocol.
    loop = asyncio.get_running_loop()
    config = dict(url="wss://example.invalid", key=os.urandom(32).hex())
    link = relay.Relay(bridge, tls, config, None)
    with socket.socket() as phone:
        phone.bind(("127.0.0.1", 0))
        phone.listen()
        phone.setblocking(False)
        with socket.socket() as bound:
            bound.bind(("127.0.0.1", 0))
            local = bound.getsockname()
        with patch.object(relay, "rendezvous", return_value=(local, phone.getsockname())):
            link.punch(os.urandom(16).hex())
            raw, source = await asyncio.wait_for(loop.sock_accept(phone), 3)
            assert source == local
            r, w = await asyncio.open_connection(sock=raw, ssl=client, server_hostname="Codex Remote", limit=8*1024*1024)
            w.write(line(dict(token=bridge.token, compact=True, routes=True)))
            assert json.loads(await r.readline())["type"] == "ready"
            assert json.loads(await r.readline())["type"] == "routes"
            w.write(line(dict(op="open", id="", sync=True)))
            assert json.loads(await r.readline())["type"] == "list"
            w.close()
            await w.wait_closed()
    print("OK: P2P source port, outbound TLS server, pinned phone and chat list")


async def handover(tmp, bridge, tls, client, port, old):
    # Exercise the real listener switch on loopback without creating a Tk window.
    win = desktop.Window.__new__(desktop.Window)
    win.bridge, win.token, win.ctx = bridge, bridge.token, tls
    win.adb, win.usb_task = None, None
    win.pin = bridge.pin
    win.store, win.address_file = tmp, tmp/"address.txt"
    win.messages, win.listener, win.relay_task = queue.Queue(), None, None
    previous, desktop.PORT = desktop.PORT, port
    try:
        launch = asyncio.create_task(win.bind("127.0.0.1", True))
        status = await asyncio.to_thread(win.messages.get, True, 3)
        if status == ("bind_failed",):
            raise AssertionError(await asyncio.to_thread(win.messages.get, True, 3))
        assert "就绪" in status, status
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


async def questions(port, client, bridge):
    # Exercise the real TLS session and JSON-RPC reader without asking a live model or touching its pending requests.
    from types import SimpleNamespace
    from unittest.mock import Mock
    cli = bridge.codex
    events, replies = asyncio.StreamReader(), Mock()
    cli.proc = SimpleNamespace(stdout=events, stdin=replies)
    listener = asyncio.create_task(cli.listen())
    tid = next(row["id"] for row in bridge.chats.values() if row["status"]=="completed")
    cli.interactive.add(tid)
    r,w = await asyncio.open_connection("127.0.0.1",port,ssl=client,server_hostname="Codex Remote",limit=8*1024*1024)

    async def read(kind):
        while True:
            msg = json.loads(await asyncio.wait_for(r.readline(), 4))
            if msg["type"] == kind:
                return msg
            assert msg["type"] in ("page", "usage", "list", "rows"), msg["type"]

    def ask(seq, blocking):
        params = dict(threadId=tid, turnId="turn", itemId=str(seq), isBlocking=blocking, questions=[
            dict(id="theme", question="主题？", header="主题", options=[dict(label="深色",description="")], isOther=False),
            dict(id="note", question="其他想法？", header="补充", options=None, isOther=True)])
        events.feed_data(line(dict(method="item/tool/requestUserInput", id=seq, params=params)))

    try:
        w.write(line(dict(token=bridge.token, compact=True, questions=True)))
        assert (await read("ready"))["questions"]
        reply = dict(type="agentMessage",id="reply",text="开始")
        events.feed_data(line(dict(method="item/started",params=dict(threadId=tid,turnId="turn",item=reply))))
        for key in ("left", "right"):
            item = dict(type="commandExecution",id=key)
            started = dict(threadId=tid,turnId="turn",item=item,startedAtMs=42)
            events.feed_data(line(dict(method="item/started",params=started)))
        events.feed_data(line(dict(method="item/completed",params=dict(threadId=tid,turnId="turn",item=item))))
        delta = dict(threadId=tid,turnId="turn",itemId="reply",delta="更新")
        events.feed_data(line(dict(method="item/agentMessage/delta",params=delta)))
        ask("req1", False)
        notice = await read("questionNotice")
        assert cli.commands[tid] == {"left": ("turn",42)}
        assert cli.preview[tid] == {"text":"开始更新"}
        assert "questions" not in notice and notice["id"]==tid
        w.write(line(dict(op="open", id=tid, sync=True)))
        prompt = (await read("questions"))["prompt"]
        assert not prompt["blocking"] and notice["key"]==prompt["key"]
        ask(2, True)
        answer = dict(op="answer", id=tid, turn="turn", key=prompt["key"], answers=["错误",None])
        w.write(line(answer))
        assert (await read("error"))["op"]=="answer"
        replies.write.assert_not_called()
        answer["answers"]=["深色","小一点"]
        w.write(line(answer))
        second=(await read("questions"))["prompt"]
        assert second["blocking"] and second["key"]!=prompt["key"]
        assert json.loads(replies.write.call_args.args[0]) == dict(id="req1", result=dict(answers={
            "theme":{"answers":["深色"]}, "note":{"answers":["小一点"]}}))
        w.write(line(answer))
        assert (await read("error"))["op"]=="answer" and replies.write.call_count==1
        w.write(line(dict(answer,key=second["key"],answers=[None,None])))
        assert (await read("questions"))["prompt"] is None
        assert json.loads(replies.write.call_args.args[0]) == dict(id=2,result=dict(answers={}))
        ask(3, True)
        assert (await read("questions"))["prompt"]
        events.feed_data(line(dict(method="serverRequest/resolved",params=dict(threadId=tid,requestId=3))))
        assert (await read("questions"))["prompt"] is None and replies.write.call_count==2
        print("OK: pending questions, async notice, option/free text, stale answer, skip and external resolution")
    finally:
        w.close()
        await w.wait_closed()
        events.feed_eof()
        await listener
        assert not cli.commands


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
        row = dict(next(v for v in bridge.chats.values() if v["status"]=="completed"), mobileStarted=True, done=123)
        tid = row["id"]
        def change(**fields):
            bridge.chats = {**bridge.chats, tid:dict(row, **fields)}
        change(status="inProgress")
        bridge.codex.preview[tid] = {"text":"开头"*1000}
        expected = bridge.db.page(tid)
        w.write(line(dict(op="open", id=tid, recent=True)))
        await read("list")
        page = await read("page")
        assert page["turns"] == expected["turns"][-1:]
        if len(expected["turns"]) > 1:
            older = await read("older")
            assert older["backfill"] and older["turns"] == expected["turns"][:-1]
            assert older["more"] == expected["more"]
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
        change(status="completed", turn="desktop", mobileStarted=False, unread=True, desktopRead=False)
        w.write(line(dict(op="open", id="", suspend=True)))
        w.write(line(dict(op="open", id="invalid")))
        await read("error")  # No completion for the desktop turn.
        desktop = bridge.chats[tid]
        change(status="completed", unread=True, desktopRead=False)
        w.write(line(dict(op="open", id="", suspend=True)))
        event = await read("completed")
        assert event["id"] == tid and event["turn"] == row["turn"] and "rows" not in event
        assert event["mobileStarted"] and not event["desktopRead"]
        assert not list(server.notices({tid:desktop}, None, {}, {}, since=desktop["done"]))
        assert list(server.notices({tid:bridge.chats[tid]}, None, {}, {}, since=row["done"])) == [event]
        # sync=True bypasses the cached rows. Supply a new receipt at the database boundary.
        refreshed = {**bridge.chats, tid:dict(row, unread=False, desktopRead=True)}
        with patch.object(bridge.db, "catalog", return_value=refreshed) as catalog:
            w.write(line(dict(op="open", id=tid, sync=True)))
            resumed = await read("list")
            catalog.assert_called_once_with(bridge.codex.running)
        bridge.last = float("inf")
        resumed_row = next(v for v in resumed["rows"] if v["id"] == tid)
        assert resumed_row["desktopRead"] and resumed_row["mobileStarted"]
        assert (await read("page"))["revision"] > page["revision"]
        await read("usage")
        # A receipt-only change must reach the list without replaying the completion or page.
        for unread in (True, False):
            change(unread=unread, desktopRead=not unread)
            w.write(line(dict(op="follow", id=tid, enabled=False)))
            assert (await read("rows"))["rows"] == [bridge.chats[tid]]
        # A previous chat's model lookup must neither block the next page nor leak a stale error.
        started, release = asyncio.Event(), asyncio.Event()

        async def picker(db, chat):
            if not chat:
                started.set()
                await release.wait()
                raise ValueError("old menu")
            return dict(type="models", id=chat, predictionMode="desktop", choices=[])

        with patch.object(bridge.codex, "picker", picker):
            w.write(line(dict(op="open", id="")))
            w.write(line(dict(op="models", id="")))
            await asyncio.wait_for(started.wait(), 3)
            w.write(line(dict(op="open", id=tid)))
            w.write(line(dict(op="models", id=tid)))
            assert (await read("page"))["id"] == tid
            await read("usage")
            release.set()
            assert (await read("models"))["id"] == tid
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


async def terminal_session(port, client, bridge):
    access = os.urandom(16).hex()

    async def connect(expected, **fields):
        r, w = await asyncio.open_connection("127.0.0.1", port, ssl=client, server_hostname="Codex Remote")
        w.write(line(dict(op="terminal", token=bridge.token, **fields)))
        packet = json.loads(await r.readline())
        assert packet["type"] == expected
        if expected != "terminal":
            w.close()
            await w.wait_closed()
            return
        assert Path(packet["cwd"]) == Path.home()
        return r, w

    await connect("locked", access=access)
    terminal = bridge.terminal
    terminal.issue()
    for _ in range(5):
        await connect("locked", access=access, code="invalid")
    assert not terminal.code
    terminal.issue()
    code = terminal.code
    r, w = await connect("terminal", access=access, code=code)
    assert not terminal.code
    await connect("locked", access=os.urandom(16).hex(), code=code)
    for target in ("", "-oProxyCommand=invalid"):
        w.write(line(dict(op="run", mode="ssh", target=target, command="echo invalid")))
        assert "error" in json.loads(await r.readline())
    cmd = "Write-Output '终端正常'" if os.name == "nt" else "echo '终端正常'"
    w.write(line(dict(op="run", mode="local", command=cmd+"\nexit 7")))
    result = json.loads(await r.readline())
    assert result["exit"] == 7 and result["output"].strip() == "终端正常"
    terminal.revoke()
    assert not await r.read()
    w.close()
    await connect("locked", access=access)
    print("OK: separate terminal grant, lockout, SSH target validation, command result and revocation")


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
        await terminal_session(port, client, bridge)
        await compact_sync(port, client, bridge)
        await peer_session(bridge, tls, client)
        await handover(tmp, bridge, tls, client, port, srv)
    await bridge.codex.close()
    # Run protocol fixtures on a separate listener after the real app server has exited.
    test = Bridge(home, token, lambda _: None)
    async with await asyncio.start_server(test.accept, "127.0.0.1", 0, ssl=tls) as listener:
        await questions(listener.sockets[0].getsockname()[1], client, test)
    print("OK: TLS, pairing, local CLI, thread list, message history and invalid ID rejection")


if __name__=="__main__":
    with tempfile.TemporaryDirectory() as d:
        conversation()
        progress(Path(d))
        documents(Path(d))
        attachments(Path(d))
        asyncio.run(asyncio.wait_for(check(Path(d)),30))
