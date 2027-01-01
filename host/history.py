"""Read Codex Desktop's local projections, including turns owned by another app-server."""
import json
import os
import re
import sqlite3
import xml.etree.ElementTree as ET
from bisect import bisect_right
from contextlib import closing
from datetime import datetime
from functools import lru_cache
from pathlib import Path
from media import local_path, media_links, safe_path


MOBILE_PREFIX = "mobile:"
DOCUMENT = re.compile(r"(?<!!)(\[[^\]\n]{1,256}\]\()<?([^()\r\n<>]{1,1024}\.(?:md|txt))>?\)", re.I)
CITATION = re.compile(r"\ue200cite(?:\ue202[\w-]+)+\ue201")
CREATED = re.compile(r'^::created-thread\{threadId="([0-9a-f-]{36})"\}[ \t]*\r?\n?', re.M)
SESSIONS = re.compile(r"<command_sessions>(?:none|running (\d+(?: \([a-z ]+\)| \d+)*)(?: \| exited; poll to collect [0-9 ,]+)?"
                      r"|exited; poll to collect [0-9 ,]+)</command_sessions>")


def document_links(text, ordinal, media=False, *, inline_media=True):
    # Offsets refer to the original message, even when it mixes documents, photos and videos.
    edits = [(m.start(), m.end(), f"{m[1]}#doc-{ordinal}-{m.start()})") for m in DOCUMENT.finditer(text)
             if not re.match(r"^(?:https?:|//|data:)", m[2], re.I)]
    if media:
        edits.extend(media_links(text, ordinal, inline_media=inline_media))
    for start, end, replacement in sorted(edits, reverse=True):
        text = text[:start] + replacement + text[end:]
    return text


def read_document(cwd, link):
    try:
        path = safe_path(cwd, local_path(link))
        if not path.is_file() or path.suffix.lower() not in (".txt", ".md"):
            raise ValueError("找不到文档，文件可能已移动或删除。")
        with path.open("rb") as f:
            data = f.read(512*1024+1)
        if len(data) > 512*1024:
            raise ValueError("文档超过 512 KB，请在电脑上查看。")
        return dict(name=path.name, text=data.decode("utf-8-sig"))
    except (OSError, UnicodeError) as exc:
        raise ValueError("无法读取文档，请在电脑上查看。") from exc


def question(text):
    if "# Files mentioned by the user:" in text and "## My request:" in text:
        return text.split("## My request:", 1)[1].strip()
    return text.strip()


def delegation(item):
    if (item.get("namespace") != "codex_app" or item.get("name") != "send_message_to_thread"
            or item.get("kind") != "delegation" or item.get("isSteer") is not True):
        return None
    data = item.get("output")
    if not isinstance(data, str) or not data.startswith("<codex_delegation>"):
        return None
    try:
        message = ET.fromstring(data)
    except ET.ParseError:
        return None
    source = message.findtext("source_thread_id")
    text = message.findtext("input")
    if source and text:
        note = dict(source=source, message=text)
        # Keep the original for copying. A mention inside inline code is literal.
        parts = re.split(r"((?<!`)`[^`\r\n]+`(?!`)|(?<![\w$])\$[A-Za-z][\w-]*:[A-Za-z][\w-]*)", text)
        if len(parts) > 1:
            segments = []
            for index, part in enumerate(parts):
                if not part:
                    continue
                if index % 2 == 0:
                    segments.append(dict(text=part))
                elif part.startswith("`"):
                    segments.append(dict(code=part[1:-1]))
                else:
                    segments.append(dict(mention=": ".join(word.capitalize() for word in part[1:].split(":"))))
            note["segments"] = segments
        return note


@lru_cache(maxsize=128)
def turn_settings(path, offset, turn):
    # The running turn keeps its own policy even when the next turn's settings change.
    with open(path, "rb") as log:
        log.seek(offset)
        for raw in log.read(128*1024).splitlines():
            if b'"type":"turn_context"' in raw[:100]:
                context = json.loads(raw)["payload"]
                if context.get("turn_id") != turn:
                    break
                full = (context.get("approval_policy") == "never"
                        and (context.get("sandbox_policy") or {}).get("type") == "danger-full-access")
                return context.get("effort"), full
    # Don't cache a missing header while the writer is still appending it.
    raise ValueError("轮次设置尚未写入。")


def turn_effort(path, offset, turn):
    try:
        return turn_settings(path, offset, turn)[0]
    except (OSError, ValueError, KeyError):
        return None


class CommandSessions:
    """A separate Desktop writer publishes running processes before commands reach SQLite."""

    def __init__(self, turn, offset):
        self.turn = turn
        self.offset = offset
        self.active = {}
        self.cells = {}
        self.waiting = None

    def read(self, path):
        try:
            with open(path, "rb") as log:
                log.seek(self.offset)
                for line in log:
                    if not line.endswith(b"\n"):
                        break
                    header = line[:384]
                    if b'"type":"task_started"' in header and json.loads(line)["payload"].get("turn_id") != self.turn:
                        break
                    self.offset += len(line)
                    if b'"type":"response_item"' not in header:
                        continue
                    if b'"type":"custom_tool_call"' in header or b'"type":"function_call"' in header:
                        self.waiting = None
                    if len(line) <= 4096 and (b"<command_sessions>" in header or b'"name":"wait"' in header
                                              or b"Script running with cell ID " in header):
                        self.observe(json.loads(line))
        except (OSError, ValueError, KeyError):
            return {}
        return self.active.copy()

    def observe(self, event):
        item = event["payload"]
        kind = item.get("type")
        # A wait may first reveal a process after an intervening message. Keep it in its original group.
        if kind == "function_call" and item.get("name") == "wait" and isinstance(item.get("arguments"), str):
            args = json.loads(item["arguments"])
            if isinstance(args, dict) and isinstance(args.get("cell_id"), str):
                self.waiting = self.cells.pop(args["cell_id"], None)
            return
        at = self.waiting or int(datetime.fromisoformat(event["timestamp"]).timestamp()*1000)
        if kind in ("custom_tool_call_output", "function_call_output") and isinstance(item.get("output"), str):
            cell = re.match(r"Script running with cell ID (\S{1,64})\r?\n", item["output"])
            if cell:
                self.cells[cell[1]] = at
        elif kind == "message" and item.get("role") == "developer" and len(item.get("content", [])) == 1:
            part = item["content"][0]
            match = SESSIONS.fullmatch(part.get("text", "")) if part.get("type") == "input_text" else None
            if match:
                self.active = {key: self.active.get(key, at) for key in re.findall(r"\d+", match[1] or "")}
                self.waiting = None


@lru_cache(maxsize=64)
def file_order(path, offset, turn, first, patches):
    # SQLite reorders keys inside a multi-file patch. Only read the matching public file records.
    order = {}
    pending = dict(patches)
    try:
        with open(path, "rb") as log:
            log.seek(offset)
            for ordinal, raw in enumerate(log, first):
                if ordinal not in pending:
                    continue
                event = json.loads(raw)["payload"]
                item = event.get("item", {})
                if (event.get("turn_id") == turn and item.get("type") == "FileChange"
                        and item.get("id") == pending[ordinal] and isinstance(item.get("changes"), dict)):
                    order[ordinal] = tuple(item["changes"])
                del pending[ordinal]
                if not pending:
                    break
    except (OSError, ValueError, KeyError):
        pass
    return order


def changed_files(patches, order):
    files = {}
    for ordinal, _, changes in patches:
        if ordinal in order:
            positions = {name: i for i, name in enumerate(order[ordinal])}
            changes = sorted(changes, key=lambda c: positions.get(c["path"], len(positions)))
        for change in changes:
            name = change["path"]
            path = Path(name)
            folder = path.parent.as_posix() if path.parent != Path(".") else ""
            action = change["kind"]["type"]
            stat = files.setdefault(name, dict(name=path.name, folder=folder, kind=action, added=0, removed=0))
            lines = change["diff"].splitlines()
            if action == "add":
                if stat["kind"] == "delete":
                    stat["kind"] = "update"
                stat["added"] += len(lines)
            elif action == "delete":
                stat["kind"] = "delete"
                stat["removed"] += len(lines)
            else:
                stat["added"] += sum(s.startswith("+") for s in lines)
                stat["removed"] += sum(s.startswith("-") for s in lines)
    return list(files.values())


def canceled_lines(changes):
    prior = {}
    canceled = 0
    for change in changes:
        kind = change["kind"]["type"]
        lines = change["diff"].splitlines()
        if kind == "add":
            prior = {i: (text, True) for i, text in enumerate(lines, 1)}
            continue
        if kind == "delete":
            canceled += sum(added for _, added in prior.values())
            prior.clear()
            continue
        current = {}
        cuts, shifts = [], [0]
        old = new = 0
        for line in lines:
            if hunk := re.match(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@", line):
                old = int(hunk[1]) + (hunk[2] == "0")
                new = int(hunk[3]) + (hunk[4] == "0")
            elif line.startswith(("-", " ")):
                text, added = prior.pop(old, (line[1:], False))
                if text != line[1:]:
                    # Desktop totals independent patches when their context no longer lines up.
                    return 0
                if line.startswith("-"):
                    canceled += added
                else:
                    current[new] = (text, added)
                    new += 1
                old += 1
            elif line.startswith("+"):
                current[new] = (line[1:], True)
                new += 1
            if new-old != shifts[-1]:
                cuts.append(old)
                shifts.append(new-old)
        for i, entry in prior.items():
            current[i+shifts[bisect_right(cuts, i)]] = entry
        prior = current
    return canceled


def net_changes(patches, files):
    # File rows include every edit. The live total excludes lines added and then removed in this turn.
    by_file = {}
    for _, _, changes in patches:
        for change in changes:
            by_file.setdefault(change["path"], []).append(change)
    canceled = sum(canceled_lines(group) for group in by_file.values() if len(group) > 1)
    return dict(added=sum(f["added"] for f in files)-canceled, removed=sum(f["removed"] for f in files)-canceled)


def activity(item):
    kind = item["type"]
    if kind == "agentMessage":
        return {"text": item["text"]}
    if kind == "commandExecution":
        action = item.get("commandActions") or []
        # Display the public action, not the shell arguments, environment or stdout.
        names = [os.path.basename(a.get("path") or "") for a in action]
        detail = "、".join(x for x in names if x)
        code = item.get("exitCode")
        if code is not None:
            detail += (" · " if detail else "") + f"退出码 {code}"
        return {"label": "已运行命令", "info": detail, "cmd": 1}
    if kind == "fileChange":
        names = [os.path.basename(c["path"]) for c in item["changes"]]
        return {"label": f"编辑了 {len(names)} 个文件", "info": "\n".join(names)}
    if kind == "webSearch":
        return {"label": "搜索网页", "info": item.get("query") or ""}
    if kind == "imageGeneration":
        return {"label": "生成图片"}
    if kind == "imageView":
        return {"label": "查看图片"}
    if kind == "contextCompaction":
        return {"label": "上下文已自动压缩"}
    if kind in ("mcpToolCall", "dynamicToolCall"):
        if item.get("server") == "codex_app":
            label = {"read_thread": "已读取聊天", "send_message_to_thread": "已向聊天发送消息",
                     "create_thread": "已创建聊天", "list_threads": "已列出聊天",
                     "list_projects": "已列出项目", "wait_threads": "已等待聊天"}.get(item["tool"])
            if label:
                if item.get("status") == "failed":
                    label = "未成功" + label[1:]
                return {"label": label}
        return {"label": item["tool"], "info": item.get("server", "")}
    return None


def add_action(steps, action):
    if not action:
        return
    if steps and steps[-1].get("cmd") and action.get("cmd"):
        prev = steps[-1]
        prev["cmd"] += 1
        prev["label"] = f"执行了 {prev['cmd']} 条命令"
        prev["info"] = "\n".join(filter(None, [prev["info"], action["info"]]))
    else:
        steps.append(action)


def summarize(actions):
    files = set()
    reads = set()
    commands = searches = 0
    labels = {}
    for step in actions:
        if step.get("cmd"):
            commands += 1
        elif step["label"] == "搜索网页":
            searches += 1
        elif "paths" in step:
            files.update(step.pop("paths"))
        elif "reads" in step:
            reads.update(step.pop("reads"))
        else:
            labels[step["label"]] = None
    if any(step.get("running") for step in actions):
        return f"正在执行 {commands} 条命令"
    if len(actions) == 1 and commands:
        return actions[0]["label"]
    parts = []
    if files:
        parts.append("已编辑一个文件" if len(files) == 1 else f"已编辑{len(files)} 个文件")
    if reads:
        parts.append("已读取一个文件" if len(reads) == 1 else f"已读取 {len(reads)} 个文件")
    if commands:
        parts.append("已运行一条命令" if commands == 1 else f"已运行 {commands} 条命令")
    if searches:
        parts.append("已搜索网页" if searches == 1 else f"已搜索网页 {searches} 次")
    return "".join(parts) + (" " if parts and labels else "") + " ".join(labels)


def timeline(events):
    # Parallel commands finish out of order. Group by start, then place asynchronous updates
    # received during a still-running group before its completion summary.
    events.sort(key=lambda e: e[0])
    result, actions, gallery = [], [], []
    end = image_at = 0
    images = None
    for at, finish, part in events + [(0, 0, {})]:
        # A steer queued during compaction is recorded when work resumes, after the divider.
        if ("message" in part and "source" not in part and result
                and result[-1].get("label") == "上下文已自动压缩"):
            result.insert(len(result)-1, part)
            continue
        if "view" in part:
            if not gallery:
                images = dict(label="查看图片", gallery=gallery)
            gallery.append(part["view"])
            image_at = at
            continue
        if "label" in part and part["label"] != "上下文已自动压缩":
            actions.append(part)
            end = max(end, finish)
            continue
        if images and end > image_at:
            result.append(images)
            images = None
        if part and end > at and ("at" in part or "label" in part):
            result.append(part)
            part = None
        if actions:
            actions[-1]["summary"] = summarize(actions)
            result.extend(actions)
            actions = []
            end = 0
        if images:
            result.append(images)
            images = None
        if part:
            result.append(part)
    return result


def read_db(file):
    db = sqlite3.connect(file.as_uri() + "?mode=ro", uri=True, timeout=2)
    db.row_factory = sqlite3.Row
    db.execute("PRAGMA query_only=ON")
    return db


class History:
    def __init__(self, home):
        self.home = home
        self.state = read_db(home / "state_5.sqlite")
        self.history = read_db(home / "thread_history_1.sqlite")
        self.queue = None
        self.origins = {}
        self.sessions = {}
        self.visible = set()
        self.metadata = {}
        self.revision = None

    def projects(self):
        path = self.home / ".codex-global-state.json"
        # Read only Desktop's project map. It is replaced atomically by the desktop client.
        try:
            stamp = path.stat().st_mtime_ns
            if stamp != self.revision:
                src = json.loads(path.read_bytes())
                self.metadata = {key: src.get(key, {}) for key in
                                 ("local-projects", "thread-project-assignments", "projectless-thread-ids")}
                self.revision = stamp
        except (OSError, ValueError):
            pass
        groups = {}
        for key, item in self.metadata.get("local-projects", {}).items():
            if item.get("rootPaths"):
                groups[key] = (item["name"], item["rootPaths"])
        for key, name, path in self.state.execute(
                "SELECT id,name,path FROM projects JOIN project_roots ON id=project_id ORDER BY project_roots.position"):
            if key not in groups:
                groups[key] = (name, [path])
            elif path not in groups[key][1]:
                groups[key][1].append(path)
        return groups

    def catalog(self, running):
        groups = self.projects()
        paths = {}
        for key, (_, roots) in groups.items():
            for root in roots:
                paths.setdefault(os.path.normcase(os.path.normpath(root.removeprefix("\\\\?\\"))), key)
        self.roots = {k: v[1][0] for k, v in groups.items()}
        self.roots["-"] = str(Path.home() / "Documents" / "Codex")
        assignments = self.metadata.get("thread-project-assignments", {})
        loose = set(self.metadata.get("projectless-thread-ids", []))
        chats = {}
        records = self.state.execute("""
          SELECT id, name, title, cwd, project_id, model, reasoning_effort, coalesce(recency_at,updated_at) AS stamp,
                 first_unread_turn IS NOT NULL AS unread, last_published_turn
          FROM threads LEFT JOIN thread_read_receipts ON thread_id=id
          WHERE archived=0 AND attached_thread_parent_id IS NULL
            AND source IN ('vscode','cli','appServer','app_server','unknown')
            AND coalesce(originator,'')!='orca_desktop'
            AND coalesce(thread_source,'')!='agent_forked_thread'
          ORDER BY stamp DESC""").fetchall()
        for row in records:
            tid = row["id"]
            key = row["project_id"] or assignments.get(tid, {}).get("projectId")
            if key not in groups:
                root = Path(row["cwd"].removeprefix("\\\\?\\"))
                key = "-" if tid in loose else paths.get(os.path.normcase(str(root)), "-")
                if (key == "-" and tid not in loose and root.name and root != Path.home()
                        and not root.is_relative_to(self.roots["-"])):
                    key = paths.setdefault(os.path.normcase(str(root)), "folder:" + tid)
                    groups[key] = (root.parent.name if root.name == "Project" else root.name, [str(root)])
                    self.roots[key] = str(root)
            last = self.latest(tid)
            live = running.get(tid)
            if not (last or live or row["title"] or row["name"]):
                continue
            state = last["status"] if last else ""
            turn = live or (last["turn_id"] if last else "")
            mobile = bool(last and turn == last["turn_id"] and self.mobile_started(tid, last))
            # A missing receipt or a receipt for the previous reply says nothing about this turn.
            desktop_read = bool(turn and not row["unread"] and row["last_published_turn"] == turn)
            title = row["name"] or question(row["title"] or "") or "新聊天"
            chats[tid] = dict(id=tid, name=" ".join(title.split())[:120], project=key,
                              group=groups[key][0] if key in groups else "未归入项目",
                              at=row["stamp"], status="inProgress" if live else state, unread=bool(row["unread"]),
                              desktopRead=desktop_read, turn=turn, mine=bool(live), mobileStarted=mobile,
                              model=row["model"], effort=row["reasoning_effort"],
                              done=(last["completed_at"] or 0) if last else 0)
        self.visible = chats.keys()
        return chats

    def latest(self, tid):
        return self.history.execute("""
          SELECT turn_id,status,completed_at,rollout_ordinal,first_user_item_id FROM thread_turns
          WHERE thread_id=? ORDER BY rollout_ordinal DESC LIMIT 1""", (tid,)).fetchone()

    def full_access(self, tid, turn=None):
        row = self.state.execute("SELECT rollout_path, sandbox_policy, approval_mode FROM threads WHERE id=?",
                                 (tid,)).fetchone()
        if not row:
            return False
        if not turn:
            # An independent desktop writer owns the native queue. Its saved policy is all we can verify.
            policy = json.loads(row["sandbox_policy"] or "{}")
            return row["approval_mode"] == "never" and policy.get("type") in ("disabled", "danger-full-access")
        header = self.history.execute("SELECT rollout_byte_offset FROM thread_turns WHERE thread_id=? AND turn_id=?",
                                      (tid, turn)).fetchone()
        if not header or header[0] is None or not row["rollout_path"]:
            return False
        try:
            return turn_settings(row["rollout_path"], header[0], turn)[1]
        except (OSError, ValueError, KeyError):
            return False

    def mobile_started(self, tid, turn):
        # Only the first message starts a turn. Don't reparse its attachments on every poll.
        first = turn["first_user_item_id"]
        if not first:
            return False
        key = (turn["turn_id"], first)
        cached = self.origins.get(tid)
        if cached and cached[0] == key:
            return cached[1]
        row = self.history.execute("""
          SELECT json_extract(item_json, '$.clientId') FROM thread_items
          WHERE thread_id=? AND turn_id=? AND item_id=?""", (tid, *key)).fetchone()
        if not row:
            return False
        mobile = (row[0] or "").startswith(MOBILE_PREFIX)
        self.origins[tid] = (key, mobile)
        return mobile

    def queued(self, tid):
        if self.queue is None:
            path = self.home / "queue_1.sqlite"
            if not path.exists():
                return []
            self.queue = read_db(path)
        entries = []
        for key, payload in self.queue.execute(
                "SELECT id,payload_json FROM queued_items WHERE thread_id=? ORDER BY queue_order", (tid,)):
            item = json.loads(payload).get("UserInput") or {}
            if item.get("client_id"):
                text = "\n".join(p["text"] for p in item["content"] if p["type"] == "text")
                entries.append(dict(id=key, text=text or "［附件］"))
        return entries

    def document(self, tid, key):
        match = re.fullmatch(r"#doc-(\d{1,18})-(\d{1,9})", key)
        if match:
            row = self.history.execute("""
                SELECT item_json FROM thread_items WHERE thread_id=? AND rollout_ordinal=?
                AND item_type='agentMessage'""", (tid, int(match[1]))).fetchone()
            if row:
                link = DOCUMENT.match(json.loads(row[0])["text"], int(match[2]))
                if link:
                    cwd = self.state.execute("SELECT cwd FROM threads WHERE id=?", (tid,)).fetchone()[0]
                    return cwd, link[2]
        raise ValueError("文档链接已失效，请重新打开聊天。")

    def related(self, tid, answered):
        # A card belongs to this reply, even if the child chat is reused later.
        row = self.history.execute("""
          SELECT json_extract(i.item_json, '$.text') FROM thread_turns t JOIN thread_items i
            ON i.thread_id=t.thread_id AND i.turn_id=t.turn_id AND i.item_id=t.final_agent_item_id
          WHERE t.thread_id=? AND t.status='completed' AND t.completed_at<=? AND t.final_agent_item_id IS NOT NULL
          ORDER BY t.rollout_ordinal DESC LIMIT 1""", (tid, answered or 2**63-1)).fetchone()
        text = row[0] if row and row[0] else ""
        text = re.sub(r"(?m)^[-*+] +", "", CITATION.sub("", text))
        preview = " ".join(text.replace("**", "").replace("`", "").split())
        return dict(id=tid, preview=preview[:120])

    def headline(self, tid, turn, after):
        # Only the standalone, public status heading shown on Desktop's live activity row.
        row = self.history.execute("""
          SELECT title FROM (
            SELECT json_extract(item_json, '$.summary[#-1]') AS title FROM thread_items
            WHERE thread_id=? AND turn_id=? AND rollout_ordinal>? AND item_type='reasoning'
            ORDER BY rollout_ordinal DESC LIMIT 1
          ) WHERE length(title) BETWEEN 5 AND 164 AND substr(title,1,2)='**' AND substr(title,-2)='**'""",
          (tid, turn, after)).fetchone()
        if row and (title := re.fullmatch(r"\*\*([^*\r\n]+)\*\*", row[0])):
            return title[1]

    def backfill(self, tid, before, media, inline_media):
        # SQLite connections belong to their creating thread. Keep older turns off the socket loop.
        db = History(self.home)
        with closing(db.history), closing(db.state):
            db.visible = self.visible
            return db.page(tid, before, limit=11, media=media, inline_media=inline_media)

    def page(self, tid, before=2**63-1, limit=12, *, media=False, inline_media=True, commands=None):
        rows = self.history.execute("""
          SELECT turn_id,status,duration_ms,started_at,final_agent_item_id,rollout_ordinal,error_json,rollout_byte_offset
          FROM thread_turns WHERE thread_id=? AND rollout_ordinal<?
          ORDER BY rollout_ordinal DESC LIMIT ?""", (tid, before, limit+1)).fetchall()
        turns = []
        path = self.state.execute("SELECT rollout_path FROM threads WHERE id=?", (tid,)).fetchone() if media else None
        timed = media and any(c[1] == "created_at_ms" for c in self.history.execute("PRAGMA table_info(thread_items)"))
        clock = "created_at_ms" if timed else "NULL"
        for row in rows[:limit]:
            msgs, steps, answers, inputs = [], [], [], []
            events, patches = [], []
            answered = None
            last_message = row["rollout_ordinal"]
            pending = dict(commands or {}) if timed and row["status"] == "inProgress" else {}
            sessions = {}
            if (timed and commands is None and row["status"] == "inProgress" and path and path[0]
                    and row["rollout_byte_offset"] is not None):
                saved = self.sessions.get(tid)
                if not saved or saved.turn != row["turn_id"]:
                    saved = CommandSessions(row["turn_id"], row["rollout_byte_offset"])
                    self.sessions[tid] = saved
                sessions = saved.read(path[0])
            # Long turns can contain megabytes of tool output. Only decode the activity metadata.
            items = self.history.execute(f"""
              SELECT item_type, rollout_ordinal, item_id, {clock}, CASE
                WHEN item_type IN ('imageGeneration','imageView') THEN NULL
                WHEN item_type='commandExecution' THEN
                  json_remove(item_json, '$.aggregatedOutput', '$.command', '$.commandActions[0].command')
                WHEN item_type='mcpToolCall' THEN json_remove(item_json, '$.arguments', '$.result')
                ELSE item_json END FROM thread_items
              WHERE thread_id=? AND turn_id=? AND item_type IN
              ('userMessage','agentMessage','commandExecution','fileChange','webSearch',
               'mcpToolCall','dynamicToolCall','imageGeneration','imageView','contextCompaction',
               'functionCallOutput') ORDER BY rollout_ordinal""",
              (tid, row["turn_id"]))
            for kind, ordinal, item_id, created, data in items:
                pending.pop(item_id, None)
                item = json.loads(data) if data else {"type": kind}
                at = created or ordinal
                if kind == "functionCallOutput":
                    if media and (note := delegation(item)):
                        last_message = ordinal
                        events.append((at, at, note))
                    continue
                if kind == "agentMessage":
                    last_message = ordinal
                    linked = document_links(item["text"], ordinal, media, inline_media=inline_media)
                    item["text"] = CITATION.sub("", linked)
                    # Progress updates can also have phase=final_answer. Desktop pins the actual reply by item ID.
                    final = row["final_agent_item_id"]
                    if row["status"] != "inProgress" and (item_id == final or (not final and item.get("phase") != "commentary")):
                        answers.append(item["text"])
                        answered = created // 1000 if created else None
                        continue
                if media and kind == "fileChange" and item.get("status") == "completed":
                    patches.append((ordinal, item_id, item["changes"]))
                if media and kind == "imageView":
                    events.append((at, at, dict(view=f"#image-{ordinal}-v")))
                    continue
                if media and kind == "imageGeneration":
                    answers.append(f"![生成图片](#image-{ordinal}-g)")
                if kind == "userMessage":
                    last_message = ordinal
                    msg = "\n".join(q.get("text", "") for q in item["content"] if q["type"] == "text")
                    photos = [f"#image-{ordinal}-u{i}" for i, q in enumerate(item["content"])
                              if media and (q["type"] == "localImage" or
                                            q["type"] == "image" and q.get("url", "").startswith("data:image/"))]
                    text = question(msg) or ("" if photos else "［附件］")
                    if steps or events:
                        followup = {"message": text, **({"images": photos} if photos else {})}
                        if media:
                            events.append((at, at, followup))
                        else:
                            steps.append(followup)
                    else:
                        inputs.extend(dict(index=len(msgs), key=photo) for photo in photos)
                        msgs.append(text)
                else:
                    if media and kind == "mcpToolCall" and item.get("tool") == "update_up_next":
                        continue
                    action = activity(item)
                    if not media:
                        add_action(steps, action)
                        continue
                    duration = item.get("durationMs") or 0
                    if kind == "fileChange":
                        action["paths"] = [c["path"] for c in item["changes"]]
                    elif kind == "commandExecution":
                        key = str(item.get("processId"))
                        if key in sessions and at + duration >= sessions[key]:
                            sessions.pop(key)
                        commands_in_item = item.get("commandActions")
                        if commands_in_item and all(c.get("type") == "read" for c in commands_in_item):
                            action = dict(label="已读取文件", info=action["info"],
                                          reads=[c.get("path") or c["name"] for c in commands_in_item])
                        elif item.get("status") == "failed":
                            action["label"] = "命令执行未成功"
                        elif duration >= 1000:
                            action["label"] = f"命令已在 {duration // 1000}s 内运行完成"
                    elif kind == "agentMessage" and created and item.get("delivery") == "async":
                        action["at"] = created // 1000
                    events.append((at, at + duration if created else at, action))
            status = row["status"]
            if status == "failed":
                error = json.loads(row["error_json"] or "{}") or {}
                answers.append("执行失败：" + str(error.get("message", "请检查电脑上的 Codex。"))[:400])
            elif status == "interrupted":
                answers.append("已停止")
            answer = "\n\n".join(answers)
            if media:
                # The history projection records commands only on completion. A command may still
                # be running in an earlier group after a steer or a message from another chat.
                starts = [ms for turn, ms in pending.values() if turn == row["turn_id"]]
                for started in starts + list(sessions.values()):
                    events.append((started, float("inf"), dict(label="正在运行命令", cmd=1, running=True)))
                steps = timeline(events)
            turns.append(dict(id=row["turn_id"], seq=row["rollout_ordinal"], user=msgs,
                              steps=steps, answer=answer, status=status,
                              ms=row["duration_ms"], start=row["started_at"]))
            if media:
                ids = dict.fromkeys(CREATED.findall(answer))
                threads = [self.related(key, answered) for key in ids if key in self.visible]
                if ids:
                    turns[-1]["answer"] = CREATED.sub("", answer).strip()
                effort = None
                order = {}
                if path and path[0] and row["rollout_byte_offset"] is not None:
                    effort = turn_effort(path[0], row["rollout_byte_offset"], row["turn_id"])
                    multi = tuple((n, key) for n, key, changes in patches if len(changes) > 1)
                    if multi:
                        order = file_order(path[0], row["rollout_byte_offset"], row["turn_id"], row["rollout_ordinal"], multi)
                headline = self.headline(tid, row["turn_id"], last_message) if status == "inProgress" else None
                files = changed_files(patches, order)
                net = net_changes(patches, files) if files and status == "inProgress" else None
                turns[-1].update(inputs=inputs, threads=threads, files=files, net=net,
                                 effort=effort, answered=answered, headline=headline)
        return {"turns": turns[::-1], "more": len(rows) > limit}
