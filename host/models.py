"""Codex model picker and the installed Codex++ Auto classifier."""
import json
import os
import re
from pathlib import Path


LEVELS = ("low", "medium", "high", "xhigh")


def gateway_url():
    # Match the configured relay, never send an untranslated sample to an arbitrary provider.
    root = Path(os.environ.get("APPDATA", Path.home()/"Library/Application Support")) / "Codex++"
    try:
        settings = json.loads((root / "user_scripts.json").read_bytes())["configs"]["user:next-step-prediction"]
        if settings.get("mode") == "gateway":
            return settings["gatewayUrl"].strip().rstrip("/")
    except (OSError, ValueError, KeyError, AttributeError, TypeError):
        pass
    return ""


async def prediction_mode(client, db, tid):
    # Only the host can opt a verified third-party provider into a new model call.
    try:
        config = (await client.call("config/read", includeLayers=False))["config"]
        provider = config.get("model_provider")
        if not provider or provider == "openai":
            return "desktop"
        if tid:
            row = db.state.execute("SELECT model_provider FROM threads WHERE id=?", (tid,)).fetchone()
            if not row or row[0] != provider:
                return "desktop"
        profile = config["model_providers"][provider]
        url = (profile.get("base_url") or "").rstrip("/")
        if not url or profile.get("requires_openai_auth"):
            return "desktop"
        account = (await client.call("account/read", refreshToken=False))["account"]
        if account is not None and account.get("type") != "apiKey":
            return "desktop"
        if provider == "custom" and url == gateway_url():
            return "gateway"
        return "model"
    except (ValueError, KeyError, OSError, TimeoutError, TypeError, AttributeError):
        return "desktop"


def auto_rules():
    root = Path(os.environ.get("APPDATA", Path.home()/"Library/Application Support")) / "Codex++"
    ext = root / "user_scripts/auto-reasoning-effort"
    try:
        state = json.loads((root / "user_scripts.json").read_bytes())
        if state["enabled"] is not True or state["scripts"].get("user:auto-reasoning-effort") is not True:
            return None
        manifest = json.loads((ext / "codexpp.json").read_bytes())
        if (manifest["id"] != ext.name or manifest["version"] != "1.1.1"
                or "renderer.js" not in manifest["renderer"]):
            return None
        # This renderer has no RPC. Read its five decision patterns as data, never execute its JS.
        script = (ext / "renderer.js").read_text("utf8")
        classifier = script.split("function classify(text, previous) {", 1)[1].split("function choose(", 1)[0]
        patterns = re.findall(r"/([^/\n]+)/\.test\(s\)", classifier)
        if len(patterns) == 5 and "s.length < 220" in classifier:
            return [re.compile(p, re.ASCII) for p in patterns]
    except (OSError, ValueError, KeyError, AttributeError, TypeError, IndexError, re.error):
        return None


def choose(rules, text, previous, allowed):
    follow, extreme, high, medium, low = rules
    s = text.strip().lower()
    if s.startswith("/") or follow.search(s):
        wanted = previous if previous in LEVELS else "medium"
    elif extreme.search(s):
        wanted = "xhigh"
    elif high.search(s) or len(re.findall(r"(?:^|\n)\s*(?:\d+[.、)]|[-*] )", s)) >= 3:
        wanted = "high"
    elif medium.search(s):
        wanted = "medium"
    elif len(s.encode("utf-16-le")) < 440 and low.search(s):
        wanted = "low"
    else:
        wanted = "medium"
    i = LEVELS.index(wanted)
    return next(level for level in LEVELS[i:] + LEVELS[:i][::-1] if level in allowed)


async def catalog(codex, db, tid):
    config = (await codex.call("config/read", includeLayers=False))["config"]
    model, effort = config.get("model"), config.get("model_reasoning_effort")
    params = {}
    if tid:
        row = db.state.execute("SELECT model,reasoning_effort,model_provider FROM threads WHERE id=?", (tid,)).fetchone()
        if row:
            model = row[0] or model
            effort = row[1] or (effort if model == config.get("model") else None)
            if row[2] and row[2] != config.get("model_provider"):
                params["modelProvider"] = row[2]
    rules = auto_rules()
    choices = []
    while True:
        page = await codex.call("model/list", **params)
        for entry in page["data"]:
            if entry["hidden"]:
                continue
            levels = [r["reasoningEffort"] for r in entry["supportedReasoningEfforts"]]
            item = dict(id=entry["model"], name=entry["displayName"], levels=levels,
                        default=entry["defaultReasoningEffort"], auto=bool(rules and set(levels).intersection(LEVELS)))
            choices.append(item)
            if not model and entry["isDefault"]:
                model = item["id"]
            if model == item["id"] and not effort:
                effort = item["default"]
        if not page.get("nextCursor"):
            break
        params["cursor"] = page["nextCursor"]
    return dict(type="models", id=tid, choices=choices, model=model, effort=effort), rules


def resolve(menu, rules, selection, text):
    if not isinstance(selection, dict):
        raise ValueError("请重新选择模型。")
    item = next((x for x in menu["choices"] if x["id"] == selection.get("model")), None)
    if not item:
        raise ValueError("该模型已不可用，请重新选择。")
    effort = selection.get("effort")
    if effort == "auto" and "auto" not in item["levels"] and item["auto"]:
        baseline = menu["effort"] if item["id"] == menu["model"] else item["default"]
        effort = choose(rules, text, baseline, item["levels"])
    if effort not in item["levels"] and (item["levels"] or effort is not None):
        raise ValueError("该思考深度已不可用，请重新选择。")
    return dict(model=item["id"], effort=effort)
