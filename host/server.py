import asyncio
import hmac
import json
import os
import shutil
import subprocess
import sys
import time
import uuid
from pathlib import Path
from history import History, activity, read_document
import models
from updates import update_package
from usage import Usage


VERSION = "1.0.7"


def line(value):
    return (json.dumps(value, ensure_ascii=False, separators=(",", ":")) + "\n").encode()


class WriterBusy(ValueError):
    pass


class SettingsBusy(WriterBusy):
    pass


class UnconfirmedSteer(ValueError):
    """The queue item was claimed, but Codex did not confirm its delivery."""


class Codex:
    def __init__(self):
        self.proc = None
        self.pending = {}
        self.seq = 0
        self.running = {}
        self.followups = {}
        self.preview = {}
        self.approvals = {}
        self.lock = asyncio.Lock()

    async def connect(self):
        if self.proc:
            return
        env = os.environ.copy()
        if sys.platform == "darwin":
            # Finder doesn't source the user's shell profile.
            env["PATH"] = os.pathsep.join((os.environ.get("PATH", os.defpath),
                                           "/opt/homebrew/bin", "/usr/local/bin", str(Path.home()/".local/bin"),
                                           "/Applications/Codex.app/Contents/Resources"))
        exe = shutil.which("codex", path=env.get("PATH"))
        if not exe:
            raise ValueError("电脑找不到 Codex CLI。")
        # Unsubscribing normally keeps a writer alive. Release it for Desktop after each turn.
        cwd = Path.home() / "Documents" / "Codex"
        cwd.mkdir(exist_ok=True, parents=True)
        self.proc = await asyncio.create_subprocess_exec(
            exe, "app-server", "--stdio", "-c", "thread_unload_delay_secs=0", limit=128*1024*1024,
            cwd=cwd, env=env,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0), stdin=-1, stdout=-1, stderr=-3)
        self.reader = asyncio.create_task(self.listen())
        await self.call("initialize", clientInfo={"name": "codex_remote_mobile", "version": VERSION},
                        capabilities={"experimentalApi": True})
        self.write({"method": "initialized"})

    def write(self, obj):
        self.proc.stdin.write(line(obj))

    def unsubscribe(self, tid):
        self.seq += 1
        self.write(dict(id=self.seq, method="thread/unsubscribe", params=dict(threadId=tid)))

    async def call(self, method, **params):
        self.seq += 1
        seq = self.seq
        f = asyncio.get_running_loop().create_future()
        self.pending[seq] = f
        try:
            self.write(dict(id=seq, method=method, params=params))
            return await asyncio.wait_for(f, 75)
        finally:
            self.pending.pop(seq, None)

    async def listen(self):
        try:
            async for buf in self.proc.stdout:
                msg = json.loads(buf)
                method, p, seq = msg.get("method"), msg.get("params") or {}, msg.get("id")
                if not method:
                    f = self.pending.get(seq)
                    if f and not f.done():
                        if "error" in msg:
                            f.set_exception(ValueError(msg["error"]["message"][:450]))
                        else:
                            f.set_result(msg["result"])
                    continue
                tid = p.get("threadId")
                if seq is not None:
                    if method in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval") and tid:
                        self.approvals[tid] = dict(key=seq, reason=p.get("reason") or "请求本次执行权限",
                                                    detail=p.get("command") or p.get("grantRoot") or "修改工作区文件")
                    else:
                        self.write({"id": seq, "error": {"code": -32601, "message": "本客户端不支持该操作"}})
                elif method == "turn/started":
                    self.running[tid] = p["turn"]["id"]
                elif method == "turn/completed":
                    self.running.pop(tid, None)
                    self.preview.pop(tid, None)
                    self.approvals.pop(tid, None)
                    # Codex drains queued input just after turn/completed. Unloading here
                    # would interrupt the next turn before its first userMessage arrives.
                    if tid not in self.followups:
                        self.unsubscribe(tid)
                elif method == "item/started":
                    item = p["item"]
                    if item["type"] == "userMessage":
                        self.consumed(tid, item.get("clientId"))
                    part = activity(item)
                    if part and item["type"] == "commandExecution":
                        part["label"] = "正在运行命令"
                    self.preview[tid] = part
                elif method == "item/agentMessage/delta":
                    part = self.preview.get(tid)
                    if part is not None:
                        part["text"] = part.get("text", "") + p["delta"]
                elif method == "item/completed":
                    self.preview.pop(tid, None)
        finally:
            for f in self.pending.values():
                if not f.done():
                    f.set_exception(ValueError("Codex 已退出，请检查电脑。"))
            self.proc = None
            self.running.clear()
            self.followups.clear()
            self.preview.clear()
            self.approvals.clear()

    def consumed(self, tid, client_id):
        ids = self.followups.get(tid)
        if ids:
            ids.discard(client_id)
            if not ids:
                del self.followups[tid]

    async def enqueue(self, tid, text):
        client_id = "mobile:" + str(uuid.uuid4())
        if tid in self.running:
            self.followups.setdefault(tid, set()).add(client_id)
        try:
            result = await self.call("thread/queue/add", threadId=tid, clientUserMessageId=client_id,
                                     input=[{"type": "text", "text": text}])
        except (ValueError, TimeoutError, OSError):
            self.consumed(tid, client_id)
            raise
        return tid, result["queuedSubmission"]["id"]

    async def queued_action(self, tid, key, *, steer, turn):
        async with self.lock:
            await self.connect()
            entries = await self.call("thread/queue/list", threadId=tid)
            entry = next((q for q in entries["data"] if q["id"] == key
                          and q["clientUserMessageId"].startswith("mobile:")), None)
            if steer and (not turn or self.running.get(tid) != turn):
                raise ValueError("当前任务已变化，请查看队列。")
            # The native queue can drain between list and delete. Only the successful
            # claimant may steer; turn/steer itself does not remove the queued item.
            if not entry or not (await self.call("thread/queue/delete", threadId=tid, queuedSubmissionId=key))["deleted"]:
                raise ValueError("这条消息已离开队列，请查看聊天记录。")
            client_id = entry["clientUserMessageId"]
            if not steer:
                self.consumed(tid, client_id)
                return
            try:
                try:
                    await self.call("turn/steer", threadId=tid, expectedTurnId=turn,
                                    input=entry["input"], clientUserMessageId=client_id)
                    return
                except ValueError:
                    if not self.proc:
                        raise
                    text = "\n".join(part["text"] for part in entry["input"] if part["type"] == "text")
                    await self.enqueue(tid, text)
            except (OSError, TimeoutError, ValueError) as exc:
                raise UnconfirmedSteer("未确认送达，请先核对聊天记录和队列。") from exc
            finally:
                self.consumed(tid, client_id)
                if self.proc and tid not in self.running and tid not in self.followups:
                    self.unsubscribe(tid)
            raise ValueError("当前任务没有接收补充，消息已重新排队。")

    async def picker(self, history, tid):
        async with self.lock:
            await self.connect()
            menu, _ = await models.catalog(self, history, tid)
            return menu

    async def send(self, history, tid, project, text, *, fork_turn=None, selection=None):
        async with self.lock:
            await self.connect()
            settings = {}
            changing = False
            if selection is not None:
                menu, rules = await models.catalog(self, history, tid)
                settings = models.resolve(menu, rules, selection, text)
                changing = any(menu[k] != v for k, v in settings.items())
            if tid:
                last = history.latest(tid)
                if tid in self.running or (last and last["status"] == "inProgress"):
                    if fork_turn is not None:
                        raise ValueError("原聊天已开始执行，请确认后重新发送。")
                    if changing:
                        raise SettingsBusy("排队消息只能沿用当前模型和思考深度。")
                    return await self.enqueue(tid, text)
                if fork_turn is not None:
                    if fork_turn != (last["turn_id"] if last else ""):
                        raise ValueError("原聊天已有新消息，请确认后重新发送。")
                    info = await self.call("thread/fork", threadId=tid, excludeTurns=True)
                    tid = info["thread"]["id"]
                else:
                    try:
                        await self.call("thread/resume", threadId=tid, excludeTurns=True)
                    except ValueError as exc:
                        if "already has an active writer" not in str(exc):
                            raise
                        if changing:
                            raise SettingsBusy("电脑正在使用这条聊天，无法替它更改模型或思考深度。") from exc
                        # The desktop writer continues to own idle chats. Its native
                        # queue wakes the same thread without a second writer.
                        try:
                            return await self.enqueue(tid, text)
                        except ValueError as rejected:
                            raise WriterBusy("电脑未接受排队请求，消息未发送。") from rejected
            else:
                cwd = history.roots[project]
                if not os.path.isdir(cwd):
                    raise ValueError("电脑上找不到这个项目的工作目录。")
                info = await self.call("thread/start", cwd=cwd, historyMode="paginated")
                tid = info["thread"]["id"]
            try:
                await self.call("turn/start", threadId=tid, input=[{"type": "text", "text": text}], **settings)
            except ValueError:
                if self.proc and tid not in self.running:
                    self.unsubscribe(tid)
                raise
            return tid, None

    async def close(self):
        if self.proc:
            self.proc.stdin.close()
            await self.proc.wait()


class Bridge:
    def __init__(self, home, token, status):
        self.db = History(home)
        self.codex = Codex()
        self.token = token
        self.status = status
        self.connected = set()
        self.chats = self.db.catalog({})
        self.last = 0

    def refresh(self):
        if time.monotonic() > self.last + 1.5:
            self.chats = self.db.catalog(self.codex.running)
            self.last = time.monotonic()
        return self.chats

    async def accept(self, reader, writer):
        try:
            hello = json.loads(await asyncio.wait_for(reader.readline(), 8))
            if not isinstance(hello, dict) or not hmac.compare_digest(str(hello.get("token","")), self.token):
                writer.write(line({"type": "denied"}))
                await writer.drain()
                return
            self.connected.add(writer)
            self.status(f"已连接 · {len(self.connected)} 台设备")
            await self.session(reader, writer, hello.get("release") is True)
        except (ConnectionError, OSError, TimeoutError, ValueError, TypeError):
            pass
        finally:
            if writer in self.connected:
                self.connected.remove(writer)
                if not self.connected:
                    self.status("等待手机连接")
            writer.close()

    async def session(self, reader, writer, release):
        opened = ""
        fork_offer = None
        cached = prev = last_page = None
        usage = last_usage = None
        next_usage = 0
        heartbeat = time.monotonic()
        while True:
            chats = self.refresh()
            if cached != chats:
                writer.write(line(dict(type="list", host=VERSION, modelPicker=True, queueActions=True,
                                       rows=list(chats.values()), now=int(time.time()))))
                cached = chats
            if opened in chats:
                chat = chats[opened]
                queued = self.db.queued(opened)
                marker = (opened, chat["status"], chat["turn"], chat["done"], queued)
                changed = prev != marker
                if changed or chat["status"] == "inProgress":
                    data = self.db.page(opened)
                    packet = line(dict(type="page", id=opened, **data, queue=queued, live=self.codex.preview.get(opened),
                                       approval=self.codex.approvals.get(opened)))
                    if packet != last_page or prev != marker:
                        writer.write(packet)
                        last_page = packet
                    prev = marker
                if changed or time.monotonic() >= next_usage:
                    if usage is None:
                        usage = Usage(self.db, opened)
                    values = await asyncio.to_thread(usage.read)
                    if changed or values != last_usage:
                        writer.write(line(dict(type="usage", id=opened, **values)))
                        last_usage = values
                    next_usage = time.monotonic() + (3 if chat["status"] == "inProgress" else 20)
            if time.monotonic() - heartbeat > 18:
                writer.write(line(dict(type="ping")))
                heartbeat = time.monotonic()
            await asyncio.wait_for(writer.drain(), 20)
            try:
                data = await asyncio.wait_for(reader.readline(), .55 if opened else 1.6)
            except TimeoutError:
                continue
            if not data:
                return
            req = json.loads(data)
            if not isinstance(req, dict):
                return
            tid, op = req.get("id", ""), req.get("op")
            try:
                if not isinstance(tid, str) or (tid and tid not in chats):
                    raise ValueError("聊天不存在或已归档。")
                if op == "open":
                    if opened != tid:
                        fork_offer = None
                        usage = None
                    opened = tid
                    prev = None
                elif op == "models":
                    writer.write(line(await self.codex.picker(self.db, tid)))
                elif op in ("checkUpdate", "downloadUpdate"):
                    writer.write(line(await asyncio.to_thread(update_package, req, release)))
                elif op == "document" and tid and tid == opened and isinstance(req.get("key"), str):
                    try:
                        source = self.db.document(tid, req["key"])
                        doc = await asyncio.to_thread(read_document, *source)
                    except ValueError as exc:
                        doc = dict(error=str(exc))
                    writer.write(line(dict(type="document", id=tid, key=req["key"], **doc)))
                elif op == "more" and tid and tid == opened and isinstance(req.get("before"), int):
                    page = self.db.page(tid, req["before"])
                    writer.write(line(dict(type="older", id=tid, **page)))
                elif op in ("send", "forkSend"):
                    text = req.get("text")
                    project = req.get("project", "-")
                    if not isinstance(text, str) or not 0 < len(text.strip()) <= 16000:
                        raise ValueError("请输入 1 至 16000 个字符。")
                    selection = req.get("selection")
                    if op == "forkSend" and (not tid or fork_offer != (tid, text, chats[tid]["turn"], selection)):
                        raise ValueError("聊天或消息已变化，请重新发送。")
                    fork_offer = None
                    if not tid and project not in self.db.roots:
                        raise ValueError("请选择一个现有项目。")
                    try:
                        fork_turn = chats[tid]["turn"] if op == "forkSend" else None
                        new_id, queued_id = await self.codex.send(self.db, tid, project, text, fork_turn=fork_turn,
                                                                selection=selection)
                    except WriterBusy as exc:
                        fork_offer = (tid, text, chats[tid]["turn"], selection)
                        code = "settingsBusy" if isinstance(exc, SettingsBusy) else "writerBusy"
                        writer.write(line(dict(type="error", op=op, id=tid, code=code, message=str(exc))))
                        continue
                    if opened == tid:
                        if new_id != tid:
                            usage = None
                        opened = new_id
                    receipt = dict(type="sent", id=new_id, origin=tid)
                    if queued_id:
                        receipt["queuedId"] = queued_id
                    writer.write(line(receipt))
                    self.last = 0
                    prev = None
                elif op in ("withdraw", "sendNow") and tid and tid == opened and isinstance(req.get("key"), str):
                    steer = op == "sendNow"
                    await self.codex.queued_action(tid, req["key"], steer=steer, turn=req.get("turn"))
                    writer.write(line(dict(type="steered" if steer else "withdrawn", id=tid, key=req["key"])))
                    prev = None
                elif op == "stop" and tid:
                    turn = self.codex.running.get(tid)
                    if not turn or turn != req.get("turn"):
                        raise ValueError("仅能停止从这里发起的当前任务。")
                    await self.codex.call("turn/interrupt", threadId=tid, turnId=turn)
                elif op == "approve" and tid:
                    approval = self.codex.approvals.get(tid)
                    if not approval or approval["key"] != req.get("key"):
                        raise ValueError("这次请求已失效。")
                    decision = "accept" if req.get("yes") is True else "decline"
                    self.codex.write({"id": approval["key"], "result": {"decision": decision}})
                    self.codex.approvals.pop(tid)
                else:
                    raise ValueError("请求不受支持。")
            except UnconfirmedSteer as e:
                writer.write(line(dict(type="error", op=op, id=tid, key=req["key"], code="unconfirmed", message=str(e))))
            except (ValueError, TimeoutError, OSError) as e:
                writer.write(line(dict(type="error", op=op, id=tid,
                                       message=str(e) or "操作超时，请核对聊天记录后再试。")))
