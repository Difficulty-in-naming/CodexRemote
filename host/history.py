"""Read Codex Desktop's local projections, including turns owned by another app-server."""
import json
import os
import re
import sqlite3
from pathlib import Path
from media import local_path, media_links, safe_path


MOBILE_PREFIX = "mobile:"
DOCUMENT = re.compile(r"(?<!!)(\[[^\]\n]{1,256}\]\()<?([^()\r\n<>]{1,1024}\.(?:md|txt))>?\)", re.I)


def document_links(text, ordinal, media=False):
    # Offsets refer to the original message, even when it mixes documents, photos and videos.
    edits = [(m.start(), m.end(), f"{m[1]}#doc-{ordinal}-{m.start()})") for m in DOCUMENT.finditer(text)
             if not re.match(r"^(?:https?:|//|data:)", m[2], re.I)]
    if media:
        edits.extend(media_links(text, ordinal))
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
    if kind in ("mcpToolCall", "dynamicToolCall"):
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
        return chats

    def latest(self, tid):
        return self.history.execute("""
          SELECT turn_id,status,completed_at,rollout_ordinal,first_user_item_id FROM thread_turns
          WHERE thread_id=? ORDER BY rollout_ordinal DESC LIMIT 1""", (tid,)).fetchone()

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
            if (item.get("client_id") or "").startswith(MOBILE_PREFIX):
                text = "\n".join(p["text"] for p in item["content"] if p["type"] == "text")
                entries.append(dict(id=key, text=text))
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

    def page(self, tid, before=2**63-1, limit=12, *, media=False):
        rows = self.history.execute("""
          SELECT turn_id,status,duration_ms,started_at,completed_at,rollout_ordinal,error_json
          FROM thread_turns WHERE thread_id=? AND rollout_ordinal<?
          ORDER BY rollout_ordinal DESC LIMIT ?""", (tid, before, limit+1)).fetchall()
        turns = []
        for row in rows[:limit]:
            msgs, steps, answers, inputs = [], [], [], []
            items = self.history.execute("""
              SELECT item_type, rollout_ordinal, CASE WHEN item_type IN ('imageGeneration','imageView') THEN NULL
                ELSE item_json END FROM thread_items
              WHERE thread_id=? AND turn_id=? AND item_type IN
              ('userMessage','agentMessage','commandExecution','fileChange','webSearch',
               'mcpToolCall','dynamicToolCall','imageGeneration','imageView') ORDER BY rollout_ordinal""",
              (tid, row["turn_id"]))
            for kind, ordinal, data in items:
                item = json.loads(data) if data else {"type": kind}
                if kind == "agentMessage":
                    item["text"] = document_links(item["text"], ordinal, media)
                if media and kind == "imageGeneration":
                    answers.append(f"![生成图片](#image-{ordinal}-g)")
                if kind == "userMessage":
                    msg = "\n".join(q.get("text", "") for q in item["content"] if q["type"] == "text")
                    photos = [f"#image-{ordinal}-u{i}" for i, q in enumerate(item["content"])
                              if media and (q["type"] == "localImage" or
                                            q["type"] == "image" and q.get("url", "").startswith("data:image/"))]
                    text = question(msg) or ("" if photos else "［附件］")
                    if steps:
                        steps.append({"message": text, **({"images": photos} if photos else {})})
                    else:
                        inputs.extend(dict(index=len(msgs), key=photo) for photo in photos)
                        msgs.append(text)
                elif kind == "agentMessage" and item.get("phase") != "commentary":
                    answers.append(item["text"])
                else:
                    add_action(steps, activity(item))
            status = row["status"]
            if status == "failed":
                error = json.loads(row["error_json"] or "{}") or {}
                answers.append("执行失败：" + str(error.get("message", "请检查电脑上的 Codex。"))[:400])
            elif status == "interrupted":
                answers.append("已停止")
            turns.append(dict(id=row["turn_id"], seq=row["rollout_ordinal"], user=msgs,
                              steps=steps, answer="\n\n".join(answers), status=status,
                              ms=row["duration_ms"], start=row["started_at"]))
            if media:
                turns[-1]["inputs"] = inputs
        return {"turns": turns[::-1], "more": len(rows) > limit}
