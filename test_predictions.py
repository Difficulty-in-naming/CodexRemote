"""Check account switching and sample routing without sending any inference requests."""
import asyncio
import sys
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).parent / "host"))
from server import Bridge, Codex, GATEWAY_PROMPT, suggestion


async def check():
    db = Mock()
    client = Codex()
    calls = []
    account = None
    advance = False
    metadata = dict(codexpp_prediction="1", prediction_source_thread_id="test",
                    prediction_source_turn_id="latest", prediction_trigger="catch_up")
    profile = {"base_url": "https://relay.example/v1/"}

    async def rpc(method, **params):
        calls.append(method)
        if method == "config/read":
            return dict(config=dict(model_provider="custom", model_providers={"custom": profile}))
        if method == "account/read":
            assert params["refreshToken"] is False
            return dict(account=account)
        if method == "thread/read":
            return dict(thread=dict(id="test", modelProvider="custom", status=dict(type="idle")))
        if method == "thread/start":
            assert params["ephemeral"] and params["isolatedDynamicTools"] and not params["dynamicTools"]
            assert params["threadSource"] == "composer_predictions" and "model" not in params
            return dict(thread=dict(id="temp", modelProvider="custom", ephemeral=True))
        if method == "thread/inject_items":
            assert params["threadId"] == "temp"
            assert [(m["role"], m["content"][0]["text"]) for m in params["items"]] == [
                ("user", "哪项失败？"), ("assistant", "连接超时。")]
            return {}
        if method == "turn/start":
            assert params["threadId"] == "temp" and params["turnTrigger"] == "composer_predictions"
            assert params["responsesapiClientMetadata"] == metadata
            assert params["input"] == [dict(type="text", text=GATEWAY_PROMPT)]
            if advance:
                db.latest.return_value = dict(turn_id="newer", status="completed")
            client.samples["temp"]["done"].set_result('{"suggestion":"如何重试？"}')
            return {}
        assert method == "thread/sample" and params["prompt"] == GATEWAY_PROMPT
        assert params["expectedTurnId"] == "latest" and params["disableMcp"]
        assert "model" not in params and params["threadId"] == "test"
        assert params["responsesapiClientMetadata"] == metadata
        return dict(sourceTurnId="latest", text='{"suggestion":"怎么修？"}')

    client.call = rpc
    client.proc = Mock()
    client.unsubscribe = Mock()
    bridge = Bridge.__new__(Bridge)
    bridge.db = db
    bridge.codex = client
    bridge.predictions = {}
    client.desktop = Codex()
    client.desktop.call = rpc
    db.queued.return_value = []
    db.latest.return_value = dict(turn_id="latest", status="completed")
    db.page.return_value = dict(turns=[dict(id="latest", status="completed", user=["哪项失败？"],
                                            steps=[], answer="连接超时。")])

    async def predict():
        return await Bridge.prediction(bridge, "test", "latest", "gateway", None)

    row = db.state.execute.return_value.fetchone
    row.return_value = ("custom",)
    with patch("models.gateway_url", return_value="https://relay.example/v1"):
        assert (await predict())["text"] == "怎么修？"
        account = dict(type="chatgpt")
        assert await client.prediction_mode(db, "test") == "desktop"
        assert not (await predict())["text"]
        assert calls.count("thread/sample") == 1 and "thread/resume" not in calls
        account = None
        client.desktop = None
        assert await predict() == dict(type="prediction", id="test", turn="latest", mode="gateway", text="如何重试？")
        client.unsubscribe.assert_called_once_with("temp")
        assert not client.samples and calls.count("thread/sample") == calls.count("turn/start") == 1
        advance = True
        assert not (await predict())["text"]
        assert calls.count("turn/start") == 2 and not client.samples
        assert not (await predict())["text"] and calls.count("turn/start") == 2
        advance = False
        args = ("test", "latest", "gateway", None, client.prediction_source)
        empty = bridge.prediction_task(*args)
        assert not (await empty)["text"]
        db.latest.return_value = dict(turn_id="latest", status="completed")
        retry = bridge.prediction_task(*args)
        assert retry is not empty and bridge.prediction_task(*args) is retry
        assert (await retry)["text"] == "如何重试？"
        assert bridge.prediction_task(*args) is retry and "thread/resume" not in calls
        row.return_value = ("openai",)
        assert await client.prediction_mode(db, "test") == "desktop"
        row.return_value = ("custom",)
        profile.update(requires_openai_auth=True)
        assert await client.prediction_mode(db, "test") == "desktop"
        profile.update(requires_openai_auth=False, base_url="https://different.example/v1")
        assert await client.prediction_mode(db, "test") == "model"

    client.composer_calls[1] = ("test", "latest")
    client.observe_prediction(dict(id=1, result=dict(sourceTurnId="old", text='{"suggestion":"过期"}')))
    assert not client.suggestions
    client.composer_calls[2] = ("test", "latest")
    client.observe_prediction(dict(id=2, result=dict(sourceTurnId="latest", text='{"suggestion":"继续吗？"}')))
    assert client.suggestions == {("test", "latest"): "继续吗？"}
    client.remember("test", "latest", "")
    assert client.suggestions["test", "latest"] == "继续吗？"
    source = client.prediction_source
    client.observe_prediction(dict(method="account/updated"))
    assert source != client.prediction_source
    assert not client.suggestions
    for text in ('{"suggestion":null}', '{"suggestion":"/run"}', '{"gateway_prediction":"unavailable"}', "invalid"):
        assert not suggestion(text)
    print("OK: gateway, occupied writer, signed-in, mismatched provider, stale sample, missing prediction")


if __name__ == "__main__":
    asyncio.run(check())
