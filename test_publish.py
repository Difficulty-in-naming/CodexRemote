"""Check independent release gates without publishing or contacting the signing host."""
from unittest.mock import patch
from ci import publish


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
