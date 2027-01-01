"""Real app servers in an isolated, signed-out Codex home, with no access to personal chats."""
import asyncio
import json
import os
import socket
import sys
import tempfile
from pathlib import Path
from websockets.asyncio.client import connect
from websockets.exceptions import ConnectionClosedError

sys.path.insert(0, str(Path(__file__).parent / "host"))
from server import Bridge, Codex, line, linked_session
from models import auto_rules, choose, LEVELS


FULL = dict(approvalPolicy="never", sandboxPolicy={"type": "dangerFullAccess"})
RESTRICTED = dict(approvalPolicy="on-request", permissions=":read-only")


class Desktop(Codex):
    def unsubscribe(self, tid):
        # Keep the chat open between turns, as a desktop window does.
        pass


async def wait_unloaded(client, tid):
    async with asyncio.timeout(8):
        while tid in (await client.call("thread/loaded/list"))["data"]:
            await asyncio.sleep(.1)


async def verify_turn(db, tid, turn, full=True):
    # Check the actual running policy, not the request or the defaults for the next turn.
    path = db.state.execute("SELECT rollout_path FROM threads WHERE id=?", (tid,)).fetchone()[0]
    async with asyncio.timeout(5):
        while True:
            for line in Path(path).read_bytes().splitlines():
                if b'"type":"turn_context"' not in line[:100]:
                    continue
                header = json.loads(line)["payload"]
                if header["turn_id"] == turn:
                    assert header["approval_policy"] == ("never" if full else "on-request")
                    assert header["sandbox_policy"]["type"] == ("danger-full-access" if full else "read-only")
                    assert db.full_access(tid, turn) is full
                    return
            await asyncio.sleep(.03)


async def verify_restored(owner, tid):
    async with asyncio.timeout(5):
        while owner.saved_access.get(tid):
            await asyncio.sleep(.03)
    info = await owner.resume(tid)
    assert info["approvalPolicy"] == "on-request" and info["sandbox"]["type"] == "readOnly"
    assert info["activePermissionProfile"]["id"] == ":read-only"


async def linked_turn(bridge, tid, request):
    address = asyncio.get_running_loop().create_future()
    status = []
    session = asyncio.create_task(linked_session(bridge.codex, address.set_result, status.append))
    url = await address
    async with connect(url.rsplit("/", 1)[0] + "/wrong") as stranger:
        try:
            await stranger.recv()
        except ConnectionClosedError as exc:
            assert exc.rcvd.code == 1008
    assert bridge.codex.desktop is None
    async with connect(url) as ws:
        async def call(method, **params):
            await ws.send(json.dumps(dict(method=method, id=1, params=params)))
            while True:
                packet = json.loads(await ws.recv())
                if "id" in packet:
                    assert packet["id"] == 1 and "error" not in packet, packet
                    return packet["result"]

        await call("initialize", clientInfo=dict(name="desktop_test", version="1"),
                   capabilities=dict(experimentalApi=True))
        assert status == ["桌面已联动"]
        await ws.send('{"method":"initialized"}')
        await call("thread/resume", threadId=tid, excludeTurns=True)
        await call("thread/settings/update", threadId=tid, **RESTRICTED)
        limited = (await call("turn/start", threadId=tid, input=[dict(type="text", text="restricted")]))["turn"]["id"]
        await verify_turn(bridge.db, tid, limited, full=False)
        assert (await request("steer", "blocked", turn=limited))["type"] == "error"
        earlier = await call("thread/queue/add", threadId=tid, clientUserMessageId="restricted-desktop",
                             input=[dict(type="text", text="keep restricted")])
        prior = earlier["queuedSubmission"]["id"]
        held = (await request("send", "held"))["queuedId"]
        assert [m["text"] for m in bridge.db.queued(tid)] == ["keep restricted", "held"]
        await verify_restored(bridge.codex.desktop, tid)
        await call("thread/queue/reorder", threadId=tid, queuedSubmissionIds=[held, prior])
        async with asyncio.timeout(5):
            while not bridge.db.full_access(tid):
                await asyncio.sleep(.02)
        await call("thread/queue/reorder", threadId=tid, queuedSubmissionIds=[prior, held])
        await verify_restored(bridge.codex.desktop, tid)
        await call("thread/queue/delete", threadId=tid, queuedSubmissionId=prior)
        async with asyncio.timeout(5):
            while not bridge.db.full_access(tid):
                await asyncio.sleep(.02)
        assert (await request("sendNow", key=held, turn=limited))["type"] == "error"
        assert bridge.db.queued(tid) == [dict(id=held, text="held")]
        assert (await request("withdraw", key=held))["type"] == "withdrawn"
        await verify_restored(bridge.codex.desktop, tid)
        await call("turn/interrupt", threadId=tid, turnId=limited)
        while tid in bridge.codex.desktop.running:
            await asyncio.sleep(.02)
        turn = (await call("turn/start", threadId=tid, input=[dict(type="text", text="desktop")], **FULL))["turn"]["id"]
        while tid not in bridge.codex.desktop.running:
            await asyncio.sleep(.02)
        bridge.last = 0
        row = bridge.refresh()[tid]
        assert row["canSteer"] and not row["mine"] and row["turn"] == turn and not row["mobileStarted"]
        assert (await request("steer", "stale", turn="old"))["type"] == "error"
        assert (await request("steer", "direct correction", turn=turn))["type"] == "sent"
        assert not bridge.db.queued(tid)
        native = await call("thread/queue/add", threadId=tid, clientUserMessageId="desktop-1",
                            input=[dict(type="text", text="desktop queue")])
        native_id = native["queuedSubmission"]["id"]
        assert bridge.db.queued(tid) == [dict(id=native_id, text="desktop queue")]
        first = (await request("send", "later"))["queuedId"]
        key = (await request("send", "send this now"))["queuedId"]
        assert (await request("sendNow", key=native_id, turn=turn))["type"] == "steered"
        assert (await request("sendNow", key=key, turn="stale"))["type"] == "error"
        assert (await request("sendNow", key=key, turn=turn)) == dict(type="steered", id=tid, key=key)
        assert (await request("sendNow", key=key, turn=turn))["type"] == "error"
        assert bridge.db.queued(tid) == [dict(id=first, text="later")]
        assert bridge.codex.desktop.running[tid] == turn
        assert (await request("withdraw", key=first))["type"] == "withdrawn"
        await call("turn/interrupt", threadId=tid, turnId=turn)
        async with asyncio.timeout(5):
            while tid in bridge.codex.desktop.running or bridge.db.latest(tid)["status"] == "inProgress":
                await asyncio.sleep(.02)
        assert not bridge.db.catalog({})[tid]["mobileStarted"]
        await call("thread/settings/update", threadId=tid, **RESTRICTED)
        sent = await request("send", "from phone")
        assert sent == dict(type="sent", origin=tid, id=tid), sent
        async with asyncio.timeout(5):
            while not bridge.codex.desktop.first_input.get(tid):
                await asyncio.sleep(.02)
        assert tid not in (await bridge.codex.call("thread/loaded/list"))["data"]
        assert (await call("thread/loaded/list"))["data"] == [tid]
        phone_turn = bridge.codex.desktop.running[tid]
        await verify_turn(bridge.db, tid, phone_turn)
        await verify_restored(bridge.codex.desktop, tid)
        bridge.last = 0
        row = bridge.refresh()[tid]
        assert row["turn"] == phone_turn and row["mobileStarted"] and row["canSteer"]
        key = (await request("send", "phone follow-up"))["queuedId"]
        assert (await request("steer", "phone correction", turn=phone_turn))["type"] == "sent"
        assert [q["id"] for q in bridge.db.queued(tid)] == [key]
        assert (await request("sendNow", key=key, turn=phone_turn))["type"] == "steered"
        assert not bridge.db.queued(tid) and bridge.codex.desktop.running[tid] == phone_turn
        await verify_restored(bridge.codex.desktop, tid)
        await call("turn/interrupt", threadId=tid, turnId=phone_turn)
        while tid in bridge.codex.desktop.running:
            await asyncio.sleep(.02)
        back = await call("turn/start", threadId=tid, input=[dict(type="text", text="from desktop")])
        assert back["turn"]["id"] != phone_turn
        while bridge.codex.desktop.running.get(tid) != back["turn"]["id"]:
            await asyncio.sleep(.02)
        await verify_turn(bridge.db, tid, back["turn"]["id"], full=False)
        disconnect = (await request("send", "pending at disconnect"))["queuedId"]
        linked = bridge.codex.desktop
        assert linked.saved_access[tid]
        # Deliver a late desktop notification while disconnect cleanup is waiting for the lock.
        async with linked.lock:
            await ws.close()
            await linked.call("thread/name/set", threadId=tid, name="Late notification")
            await linked.call("thread/loaded/list")
    await session
    assert bridge.codex.desktop is None
    assert not bridge.db.full_access(tid)
    assert (await request("withdraw", key=disconnect))["type"] == "withdrawn"
    row = bridge.db.catalog({})[tid]
    assert row["turn"] == back["turn"]["id"] and not row["mobileStarted"]


async def check(home):
    owner = Desktop()
    await owner.connect()
    info = await owner.call("thread/start", cwd=str(home), historyMode="paginated", sandbox="read-only")
    tid = info["thread"]["id"]
    await owner.call("thread/inject_items", threadId=tid, items=[
        dict(type="message", role="user", content=[dict(type="input_text", text="writer test")])])
    await owner.call("thread/name/set", threadId=tid, name="Writer test")
    bridge = Bridge(home, "", lambda _: None)
    local, remote = socket.socketpair()
    reader, writer = await asyncio.open_connection(sock=local)
    client, phone = await asyncio.open_connection(sock=remote)
    session = asyncio.create_task(bridge.session(reader, writer, release=True))

    async def request(op, text="", **params):
        phone.write(line(dict(op=op, id=tid, text=text, **params)))
        while True:
            msg = json.loads(await client.readline())
            if msg["type"] in ("error", "sent", "withdrawn", "steered"):
                return msg

    async def shell(server, command):
        await server.call("thread/shellCommand", threadId=tid, command=command)
        async with asyncio.timeout(5):
            while tid not in server.running:
                await asyncio.sleep(.02)

    async def check_turn(server, text):
        async with asyncio.timeout(18):
            # SQLite can show the new message before the server delivers turn/started.
            while True:
                latest = bridge.db.page(tid)["turns"][-1]
                if latest["user"] == [text] and server.running.get(tid) == latest["id"]:
                    break
                await asyncio.sleep(.05)
            turn = latest["id"]
            assert bridge.db.latest(tid)["turn_id"] == turn
            assert not bridge.db.queued(tid)
            await verify_turn(bridge.db, tid, turn)
            await server.call("turn/interrupt", threadId=tid, turnId=turn)
            while tid in server.running:
                await asyncio.sleep(.05)
        assert [t["user"] for t in bridge.db.page(tid)["turns"]].count([text]) == 1
        chats = bridge.db.catalog({})
        assert set(chats) == {tid} and chats[tid]["mobileStarted"]

    try:
        phone.write(line(dict(op="open", id=tid)))
        assert (await request("forkSend", "unsolicited"))["type"] == "error"
        await shell(owner, "Write-Output ready")
        while tid in owner.running:
            await asyncio.sleep(.05)
        assert bridge.db.latest(tid)["status"] == "completed"
        assert not bridge.db.catalog({})[tid]["mobileStarted"]
        bridge.last = 0
        turn = bridge.refresh()[tid]["turn"]
        phone.write(line(dict(op="models", id=tid)))
        while (menu := json.loads(await client.readline()))["type"] != "models":
            assert menu["type"] != "error", menu
        assert menu["predictionMode"] == "desktop"
        low = next(m["id"] for m in menu["choices"] if "low" in m["levels"])
        phone.write(line(dict(op="predict", id=tid, turn=turn, model=low)))
        phone.write(line(dict(op="predict", id=tid, turn=turn, mode="gateway")))
        phone.write(line(dict(op="predict", id=tid, turn=turn, mode="desktop")))
        bridge.codex.observe_prediction(dict(method="thread/prediction/updated",
                params=dict(threadId=tid, sourceTurnId=turn, result=dict(type="completed", text="哪一项失败了？"))))
        while (packet := json.loads(await client.readline()))["type"] != "prediction":
            assert packet["type"] in ("page", "list", "usage"), packet
        assert packet == dict(type="prediction", id=tid, turn=turn, mode="desktop", text="哪一项失败了？"), packet
        assert not bridge.predictions and not bridge.codex.samples
        bridge.codex.observe_prediction(dict(method="account/updated"))
        while (updated := json.loads(await client.readline()))["type"] != "models":
            assert updated["type"] in ("page", "list", "usage"), updated
        assert updated["predictionMode"] == "desktop"
        print("Desktop: relayed one native suggestion, rejected legacy and forced paid samples")
        alternative=next(m for m in menu["choices"] if m["id"]!=info["model"] and "high" in m["levels"])
        selected=dict(model=alternative["id"],effort="high")
        assert (await request("send","invalid",selection=dict(selected,effort="not-an-effort")))["type"]=="error"
        assert (await request("send","change model",selection=selected))["code"]=="settingsBusy"
        blocked = await request("send", "restricted desktop")
        assert blocked["type"] == "error" and "完全访问" in blocked["message"], blocked
        assert not bridge.db.queued(tid)
        await owner.call("thread/settings/update", threadId=tid, **FULL)
        async with asyncio.timeout(5):
            while not bridge.db.full_access(tid):
                await asyncio.sleep(.02)
        start = asyncio.get_running_loop().time()
        msg = await request("send", "after desktop answer")
        assert msg["id"] == tid and msg["queuedId"], msg
        await check_turn(owner, "after desktop answer")
        print("Idle writer: original chat received the message in %.2fs" %
              (asyncio.get_running_loop().time() - start))
        await shell(owner, "Start-Sleep -Milliseconds 1800")
        msg = await request("send", "withdraw me")
        assert bridge.db.queued(tid) == [dict(id=msg["queuedId"], text="withdraw me")]
        assert (await request("sendNow", key=msg["queuedId"], turn=owner.running[tid]))["type"] == "error"
        assert bridge.db.queued(tid)[0]["id"] == msg["queuedId"]
        assert (await request("withdraw", key=msg["queuedId"]))["type"] == "withdrawn"
        assert not bridge.db.queued(tid)
        assert (await request("send", "during desktop turn"))["queuedId"]
        await check_turn(owner, "during desktop turn")
        assert not any("withdraw me" in t["user"] for t in bridge.db.page(tid)["turns"])
        await owner.call("thread/settings/update", threadId=tid, **RESTRICTED)
        await owner.call("thread/unsubscribe", threadId=tid)
        await wait_unloaded(owner, tid)
        if alternative["auto"]:
            rules=auto_rules()
            assert [choose(rules,s,"high",LEVELS) for s in ["翻译","排查报错","重构","数据丢失","继续"]]==["low","medium","high","xhigh","high"]
            selected["effort"]="auto"
        result = await request("send", "refactor", selection=selected)
        assert result == dict(type="sent", origin=tid, id=tid), result
        async with asyncio.timeout(8):
            while tid not in bridge.codex.running:
                await asyncio.sleep(.02)
        turn = bridge.codex.running[tid]
        await verify_turn(bridge.db, tid, turn)
        await verify_restored(bridge.codex, tid)
        active=(await bridge.codex.call("thread/read",threadId=tid))["thread"]
        assert active["model"]==selected["model"] and active["reasoningEffort"]=="high"
        print("Verified turn model / effort:",active["model"],selected["effort"],"->",active["reasoningEffort"])
        first = (await request("send", "queued first", selection=dict(model=info["model"], effort="low")))["queuedId"]
        second = (await request("send", "steer this"))["queuedId"]
        assert [q["id"] for q in bridge.db.queued(tid)] == [first, second]
        assert (await request("sendNow", key=second, turn="stale"))["type"] == "error"
        assert (await request("sendNow", key=second, turn=turn)) == dict(type="steered", id=tid, key=second)
        assert (await request("sendNow", key=second, turn=turn))["type"] == "error"
        assert bridge.codex.running[tid] == turn
        assert [q["id"] for q in bridge.db.queued(tid)] == [first]
        assert (await request("withdraw", key=first))["type"] == "withdrawn"
        await bridge.codex.call("turn/interrupt", threadId=tid, turnId=turn)
        await wait_unloaded(bridge.codex, tid)
        assert bridge.db.catalog({})[tid]["mobileStarted"]
        await bridge.codex.resume(tid)
        await shell(bridge.codex, "Start-Sleep -Milliseconds 900")
        external = (await request("send", "withdraw on desktop"))["queuedId"]
        assert (await owner.call("thread/queue/delete", threadId=tid, queuedSubmissionId=external))["deleted"]
        await wait_unloaded(bridge.codex, tid)
        assert bridge.db.latest(tid)["status"] == "completed"
        assert not bridge.db.full_access(tid)
        assert (await request("send", "stop with queue"))["type"] == "sent"
        while tid not in bridge.codex.running:
            await asyncio.sleep(.02)
        paused = (await request("send", "paused item"))["queuedId"]
        turn = bridge.codex.running[tid]
        await bridge.codex.call("turn/interrupt",threadId=tid,turnId=turn)
        await wait_unloaded(bridge.codex, tid)
        assert not bridge.db.full_access(tid)
        extra = (await request("send", "still paused"))["queuedId"]
        assert [q["id"] for q in bridge.db.queued(tid)] == [paused, extra]
        assert not bridge.db.full_access(tid)
        assert (await request("withdraw", key=extra))["type"] == "withdrawn"
        assert (await request("startQueued", key=paused, turn="stale"))["type"] == "error"
        assert (await request("startQueued", key=paused, turn=turn))["type"] == "steered"
        await check_turn(bridge.codex, "paused item")
        await wait_unloaded(bridge.codex, tid)
        assert not bridge.db.full_access(tid)
        await bridge.codex.call("thread/resume", threadId=tid, excludeTurns=True)
        await shell(bridge.codex, "Start-Sleep -Milliseconds 900")
        assert (await request("send", "during mobile turn"))["queuedId"]
        await check_turn(bridge.codex, "during mobile turn")
        await wait_unloaded(bridge.codex, tid)
        assert not bridge.db.full_access(tid)
        await linked_turn(bridge, tid, request)
        await owner.call("thread/resume", threadId=tid, excludeTurns=True)
        project = bridge.db.catalog({})[tid]["project"]
        new_id, key = await bridge.codex.send(bridge.db, "", project, "new mobile chat")
        assert new_id != tid and key is None
        async with asyncio.timeout(6):
            while new_id not in bridge.codex.first_input:
                await asyncio.sleep(.03)
        new_turn = bridge.codex.running[new_id]
        await verify_turn(bridge.db, new_id, new_turn)
        await bridge.codex.call("turn/interrupt", threadId=new_id, turnId=new_turn)
        print("OK: mobile full access and restored desktop policy, including paused and automatic queue starts")
        print("OK: shared queue, direct/queued steer, stale actions, desktop withdrawal, paused queue, same-thread handoff")
    finally:
        phone.close()
        await session
        writer.close()
        await asyncio.gather(owner.close(), bridge.codex.close())
        bridge.db.state.close()
        bridge.db.history.close()
        if bridge.db.queue:
            bridge.db.queue.close()


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as tmp:
        for key in list(os.environ):
            if key.upper().startswith(("CODEX_", "OPENAI_")):
                del os.environ[key]
        os.environ["CODEX_HOME"] = tmp
        # An unrelated marketplace clone can keep the temporary home locked on Windows.
        (Path(tmp)/"config.toml").write_text("[features]\nplugins = false\n", encoding="utf-8")
        asyncio.run(asyncio.wait_for(check(Path(tmp)), 75))
