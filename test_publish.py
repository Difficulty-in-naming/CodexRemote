"""Check independent release gates without publishing or contacting the signing host."""
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
from ci import publish
from ci.artifacts import install


with TemporaryDirectory() as temp:
    out = Path(temp)
    stage = out / "staging"
    stage.mkdir()
    keep = ["CodexRemote-1.0.9.apk", "CodexRemote-1.0.9-macOS-arm64.zip", "notes.txt"]
    for name in keep + ["CodexRemote-1.0.9-preview.apk", "CodexRemote-1.0.9-Windows-x64.zip"]:
        (out / name).touch()
    for suffix in ("-preview.apk", "-Windows-x64.zip"):
        new = stage / ("CodexRemote-1.0.10" + suffix)
        new.write_bytes(b"verified")
        assert install(new, out).read_bytes() == b"verified"
        assert not (out / ("CodexRemote-1.0.9" + suffix)).exists()
    assert all((out / name).exists() for name in keep)
    old = stage / "CodexRemote-1.0.9-Windows-x64.zip"
    old.touch()
    try:
        install(old, out)
    except FileExistsError:
        assert (out / new.name).read_bytes() == b"verified"
    else:
        raise AssertionError("replaced a newer build")


def job(name, result):
    return dict(name=name, status="completed" if result else "queued", conclusion=result)


jobs = [job("macOS-arm64", None), job("android", "success"), job("Windows-x64", "success")]
with patch.object(publish, "api", return_value=dict(jobs=jobs)), patch.object(publish.time, "sleep", side_effect=AssertionError):
    assert list(publish.ready_jobs("1", ["android"])) == ["android"]
    jobs[0] = job("macOS-arm64", "cancelled")
    assert list(publish.ready_jobs("1", publish.desktop)) == ["Windows-x64"]
    jobs[1] = job("android", "failure")
    try:
        next(publish.ready_jobs("1", ["android"]))
    except SystemExit as exc:
        assert "Android" in str(exc)
    else:
        raise AssertionError("allowed signing a failed Android job")
print("OK: Android publishes independently; failed jobs cannot supply packages")
