"""Per-chat usage from local Codex events. Only four readings leave the computer."""
import json
import re
import time
from datetime import datetime
from pathlib import Path


# Match this desktop's Codex++ status line: USD per million input, cached and output tokens.
PRICES = {
    "gpt-6.3-astra": (8, .4, 40), "gpt-6.2-astra": (8, .4, 40),
    "gpt-6-astra": (10, 1, 50), "gpt-6.2-sol": (2, .1, 10),
    "gpt-6.1-sol": (2, .1, 10), "gpt-6-sol": (2, .2, 10),
    "gpt-6.1-terra": (1, .05, 5), "gpt-6-luna": (.1, .01, .5),
    "gpt-5.6-sol": (5, .5, 30), "gpt-5.6-terra": (2, .2, 12),
    "gpt-5.6-luna": (.2, .02, 1.2), "gpt-5.5": (5, .5, 30),
    "gpt-5.4": (2.5, .25, 15),
}


def remaining(home):
    try:
        snapshots = (p for p in (home / "cache/codex-quota").glob("*.json")
                     if re.fullmatch(r"[a-f0-9]{64}", p.stem))
        latest = max(snapshots, key=lambda p: p.stat().st_mtime_ns)
        data = json.loads(latest.read_bytes())
        if not 0 <= time.time() - datetime.fromisoformat(data["updatedAt"]).timestamp() <= 180:
            return None
        windows = data["quota"]
        q = next((item for item in windows if "周" in item["label"]), windows[0])
        value = q["remainingPercent"]
        if isinstance(value, (float, int)) and 0 <= value <= 100:
            return value
    except (OSError, ValueError, KeyError, TypeError, IndexError):
        return None


class Usage:
    def __init__(self, db, tid):
        self.home = db.home
        row = db.state.execute("SELECT rollout_path FROM threads WHERE id=?", (tid,)).fetchone()
        self.file = Path(row[0]) if row and row[0] else None
        self.offset = self.inputs = self.hits = self.output = self.seconds = 0
        self.turn = self.previous = self.rates = self.usd = None
        self.partial = False
        self.seen = set()

    def add(self, event):
        p = event["payload"]
        if event["type"] == "turn_context" or p.get("type") == "task_started":
            if p.get("turn_id") != self.turn:
                self.turn = p.get("turn_id")
                self.previous = self.rates = None
                self.output = self.seconds = 0
            if "model" in p:
                model = p["model"].split("/")[-1].lower()
                self.rates = PRICES.get(re.sub(r"-\d{4}-\d\d-\d\d$", "", model))
            return
        if p.get("type") != "token_count" or not p.get("info"):
            return
        total = p["info"]["total_token_usage"]
        last = p["info"]["last_token_usage"]
        n, out = last["input_tokens"], last["output_tokens"]
        hit = min(n, last.get("cached_input_tokens", 0))
        key = (self.turn, total["total_tokens"], n, hit, out)
        if key in self.seen or not n + out:
            return
        stamp = datetime.fromisoformat(event["timestamp"]).timestamp()
        count = total["output_tokens"]
        if self.previous:
            elapsed = stamp - self.previous[0]
            if .5 <= elapsed <= 120 and count > self.previous[1]:
                self.output += count - self.previous[1]
                self.seconds += elapsed
        self.previous = stamp, count
        self.seen.add(key)
        self.inputs += n
        self.hits += hit
        if self.rates:
            normal, cached, output = self.rates
            cost = (n-hit)*normal + hit*cached
            long = n > 272000
            self.usd = (self.usd or 0) + (cost*(2 if long else 1) + out*output*(1.5 if long else 1))/1e6
        else:
            self.partial = True

    def read(self):
        result = dict(remaining=remaining(self.home))
        if not self.file:
            return result
        try:
            with self.file.open("rb") as log:
                log.seek(self.offset)
                for raw in log:
                    if not raw.endswith(b"\n"):
                        break
                    self.offset += len(raw)
                    if not any(tag in raw[:200] for tag in (b'"token_count"', b'"turn_context"', b'"task_started"')):
                        continue
                    try:
                        self.add(json.loads(raw))
                    except (ValueError, TypeError, KeyError, AttributeError):
                        self.partial = True
        except OSError:
            return result
        result.update(tps=self.output/self.seconds if self.seconds else None,
                      hit=100*self.hits/self.inputs if self.inputs else None, usd=self.usd, partial=self.partial)
        return result
