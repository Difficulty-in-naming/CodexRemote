import json
import sqlite3
import sys
import tempfile
from datetime import datetime, timezone
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent / "host"))
from usage import Usage, remaining
import updates


def sample(second, n, hit, out):
    return dict(type="event_msg", timestamp=f"2026-12-22T00:00:0{second}Z",
                payload=dict(type="token_count", info=dict(
                    total_token_usage=dict(total_tokens=1000000*second, output_tokens=100*second),
                    last_token_usage=dict(input_tokens=n, cached_input_tokens=hit, output_tokens=out))))


with tempfile.TemporaryDirectory() as tmp:
    home = Path(tmp)
    cache = home / "cache/codex-quota"
    cache.mkdir(parents=True)
    snapshot = cache / ("a"*64 + ".json")
    data = dict(quota=[dict(label="5 小时", remainingPercent=70), dict(label="周额度", remainingPercent=0)],
                updatedAt=datetime.now(timezone.utc).isoformat())
    snapshot.write_text(json.dumps(data))
    log = home / "session.jsonl"
    db = sqlite3.connect(":memory:")
    db.execute("CREATE TABLE threads (id,rollout_path)")
    db.execute("INSERT INTO threads VALUES ('a',?)", (str(log),))
    u = Usage(SimpleNamespace(home=home, state=db), "a")
    turn = dict(type="turn_context", payload=dict(turn_id="a", model="gpt-6.3-astra"))
    first = sample(1, 100000, 80000, 100)
    log.write_text("".join(json.dumps(x)+"\n" for x in (turn, first, first, sample(3, 300000, 200000, 200))))
    values = u.read()
    assert u.read() == values and values["remaining"] == 0 and values["hit"] == 70 and values["tps"] == 100
    assert not values["partial"] and abs(values["usd"] - (.16+.032+.004+1.6+.16+.012)) < 1e-9
    with log.open("a") as f:
        f.write(json.dumps(dict(type="turn_context", payload=dict(turn_id="b", model="unknown")))+"\n")
        f.write(json.dumps(sample(4, 50, 0, 100))+"\n")
    assert u.read()["partial"] and u.read()["usd"] == values["usd"] and u.read()["tps"] is None
    data["updatedAt"] = "2020-12-22T00:00:00Z"
    snapshot.write_text(json.dumps(data))
    assert remaining(home) is None
    db.close()
    updates.RELEASES = home
    for name in ("1.0.9", "1.0.10", "1.2.3-backup"):
        (home/f"CodexRemote-{name}-preview.apk").touch()
    (home/"CodexRemote-1.0.7.apk").write_bytes(b"apk")
    assert updates.update_package(dict(op="checkUpdate")) == dict(type="update", version="1.0.10")
    assert updates.update_package(dict(op="downloadUpdate", version="1.0.7"), True)["apk"] == "YXBr"
    try:
        updates.update_package(dict(op="downloadUpdate", version="../1.0.9"))
    except ValueError:
        pass
    else:
        raise AssertionError("invalid update request accepted")
    release = updates.RELEASE_PAGE.removesuffix("latest")
    tag = release + "tag/v1.0.10"
    for target in ("Windows-x64", "macOS-arm64"):
        assert updates.desktop_release(tag, "1.0.9", target) == (
            "1.0.10", release + f"download/v1.0.10/CodexRemote-1.0.10-{target}.zip")
        assert updates.desktop_release(tag, "1.0.10", target) == ("1.0.10", None)
    missing = updates.urllib.error.HTTPError(tag, 404, "Not Found", {}, None)
    with patch.object(updates.urllib.request, "urlopen") as fetch:
        fetch.return_value.__enter__.return_value.geturl.return_value = tag
        fetch.side_effect = [fetch.return_value, missing]
        try:
            updates.check_desktop("1.0.9")
        except ValueError as exc:
            assert "尚未发布" in str(exc)
        else:
            raise AssertionError("offered a missing desktop package")
    for bad in (tag.replace("github.com", "example.org"), tag + "-rc1", tag + "/other"):
        try:
            updates.desktop_release(bad, "1.0.9", "Windows-x64")
        except ValueError:
            continue
        raise AssertionError(bad)
    print("OK: usage, cache, per-call pricing, quota expiry, local and GitHub release selection")
