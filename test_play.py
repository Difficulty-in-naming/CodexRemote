"""Run with python test_play.py. No Unity instance, credentials or phone needed."""
import asyncio
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import patch
import json
import sqlite3
import sys
import time

from PIL import Image
sys.path.insert(0, str(Path(__file__).parent/"host"))
from play import Play, feedback_input, save_photo, message


def feedback():
    db = sqlite3.connect(":memory:")
    history = SimpleNamespace(state=db)
    db.execute("CREATE TABLE threads (id, cwd)")
    with TemporaryDirectory() as tmp:
        root = Path(tmp).resolve()
        db.execute("INSERT INTO threads VALUES ('a', ?),('b', ?)", (str(root), str(root/"other")))
        jpg = BytesIO()
        Image.new("RGB", (32, 64)).save(jpg, "JPEG")
        photo = save_photo(root, jpg.getvalue())
        text = f"问题\n![试玩截图]({photo.as_posix()})"
        assert feedback_input(history, "a", text) == [
            {"type": "text", "text": text}, {"type": "localImage", "path": str(photo)}]
        try:
            feedback_input(history, "b", text)
        except ValueError:
            pass
        else:
            raise AssertionError("accepted a different project's screenshot")
    db.close()


async def start_game():
    root = Path.cwd().resolve()
    reader = asyncio.StreamReader()
    output = SimpleNamespace(write=lambda _: None, drain=lambda: asyncio.sleep(0), is_closing=lambda: False)
    play = Play(reader, output)
    other = dict(projectPath=str(root.parent), state="ready")
    stopped = dict(projectPath=str(root), playMode="stopped")
    playing = dict(stopped, playMode="playing")
    with patch("play.cli") as cli:
        cli.return_value = dict(instances=[other])
        assert not await play.prepare(root, False)
        assert cli.await_count == 1
        cli.reset_mock()
        cli.side_effect = [dict(instances=[other]), {}, stopped, None, playing]
        assert await play.prepare(root, True)
        calls = [c.args for c in cli.await_args_list]
        assert calls[1][:3] == ("open", str(root), "--until-ready")
        assert calls[3] == ("command", "editor.playmode", "start", "--project-path", str(root))
        assert all(str(root) in args for args in calls)
        cli.reset_mock()
        cli.side_effect = [dict(instances=[dict(projectPath=str(root), state="ready")]), playing]
        assert await play.prepare(root, True) and cli.await_count == 2
        cli.side_effect = [dict(instances=[]), {}, dict(stopped, projectPath=str(root.parent))]
        try:
            await play.prepare(root, True)
        except ValueError as error:
            assert "不匹配" in str(error)
        else:
            raise AssertionError("started a different project")


async def snapshots():
    class Replies(BytesIO):
        async def drain(self):
            pass

    with TemporaryDirectory() as tmp:
        root = Path(tmp).resolve()
        reader = asyncio.StreamReader()
        replies = Replies()
        stream = Play(reader, replies)
        stream.info = {"scene": "Home", "width": 1080, "height": 2300}
        jpeg = BytesIO()
        Image.new("RGB", (32, 64)).save(jpeg, "JPEG")
        data = jpeg.getvalue()
        for options in ({"keep": True}, {}):
            reader.feed_data(message("test", op="snapshot", size=len(data), **options)+data)
        await asyncio.wait_for(stream.receive(root), 3)
        first, last = map(json.loads, replies.getvalue().splitlines())
        assert first["keep"] is True and last["keep"] is False
        assert first["path"] != last["path"]
        assert all(Path(item["path"]).is_file() for item in (first, last))


def pacing():
    stream = Play(None, None)
    for i, delay in enumerate((.25, .25, .25, .25), 1):
        stream.sent = i
        stream.times[i] = time.monotonic()-delay
        stream.last_change -= 5
        stream.adapt(i)
        stream.adapt(i)
        assert stream.ack == i and not stream.times
    assert stream.rate == 600 and stream.fps == 18
    for i in range(5, 25):
        stream.sent = i
        stream.times[i] = time.monotonic()-.04
        stream.last_change -= 5
        stream.adapt(i)
    assert stream.rate == 3600 and stream.fps == 60


async def uninterrupted_stream():
    stream = Play(None, None)
    rates = [3600, 1800, 900, 3600]
    sent = asyncio.Queue()
    stream.out = SimpleNamespace(write=lambda data: sent.put_nowait(data), drain=lambda: asyncio.sleep(0))
    with patch("play.Encoder") as encoder:
        encoder.return_value.encode.side_effect = lambda pixels, rate: bytes(str(rate), "ascii")
        encoder.return_value.name = encoder.return_value.codec = "hevc"
        encoder.return_value.rate = 3600
        task = asyncio.create_task(stream.stream(2, 2, True))
        try:
            for rate in rates:
                stream.rate = rate
                await stream.latest.put(bytes(20))
                packet = await asyncio.wait_for(sent.get(), 1)
                assert int(packet.split(b"\n", 1)[1]) == rate
            encoder.assert_called_once_with("hevc", 2, 2)
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)


if __name__ == "__main__":
    feedback()
    asyncio.run(start_game())
    asyncio.run(snapshots())
    pacing()
    asyncio.run(uninterrupted_stream())
    print("OK: project launch, play mode, screenshot scope, feedback input, backoff and recovery")
