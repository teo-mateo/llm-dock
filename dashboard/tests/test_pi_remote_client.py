import base64
import hashlib
import json
from dataclasses import replace

import pytest

from pi_remote.bus import EventBus
from pi_remote.client import PiRemoteClient
from pi_remote.command_queue import CommandQueue
from pi_remote.commands import CommandResult
from pi_remote.events import Event, EventsFrame
from pi_remote.frames import HelloFrame, ModelRef
from pi_remote.handler import PiRemoteHandler
from pi_remote.limits import RateLimiter
from pi_remote.registry import PresenceRegistry
from pi_remote.store import PiRemoteDB


def hello(instance_id="i1"):
    return HelloFrame(
        session_id="s1",
        instance_id=instance_id,
        session_file=None,
        cwd="/tmp",
        name="probe",
        pid=1,
        model=ModelRef(provider="mistral", id="mistral-small-latest"),
        thinking_level="high",
        reason="startup",
        previous_session_id=None,
        parent_session_id=None,
        pi_version="1.0.4",
        ext_version="0.1.0",
    )


@pytest.fixture
def env():
    store = PiRemoteDB(":memory:")
    registry = PresenceRegistry()
    bus = EventBus()
    queue = CommandQueue()
    limiter = RateLimiter()
    client = PiRemoteClient(store, registry, bus, queue, limiter, lambda: 1000)
    handler = PiRemoteHandler(registry, store, queue=queue)
    try:
        yield {"client": client, "store": store, "registry": registry, "handler": handler}
    finally:
        bus.close()
        store.close()


def _ended_session(env, instance_id="i1"):
    frame = hello(instance_id)
    env["store"].sessions.upsert(frame, 1000)
    env["store"].sessions.end(frame.session_id, instance_id, "bye", 1200)


def _capture(env, instance_id="i1"):
    env["store"].events.ingest(
        EventsFrame(
            "s1",
            instance_id,
            (
                Event(1, 1000, "state", {"state": "idle"}),
                Event(
                    2, 1001, "prompt_open",
                    {
                        "prompt_id": "p1", "kind": "approval", "title": "Approve?",
                        "message": None, "options": [], "allow_free_text": False,
                        "timeout_ms": None,
                    },
                ),
            ),
        ),
        1000,
    )


def _count(store, table):
    with store._connection() as conn:
        return conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]


def test_delete_session_removes_the_session_and_everything_captured_for_it(env):
    _ended_session(env)
    _capture(env)
    attachment_id = env["store"].attachments.insert("s1", "image/jpeg", b"x", 1050)
    command = env["client"].queue.enqueue(("s1", "i1"), "abort", {}, 1100)
    env["store"].commands.record(command, ("s1", "i1"))

    assert env["client"].delete_session(("s1", "i1")) is None

    assert env["store"].sessions.get("s1", "i1") is None
    assert _count(env["store"], "pi_events") == 0
    assert _count(env["store"], "pi_prompts") == 0
    assert env["store"].attachments.get(attachment_id) is None
    assert env["store"].commands.get(command.command_id) is None
    assert env["client"].queue.take(("s1", "i1"), 1200, 0) == []


def test_delete_session_refuses_while_the_extension_is_heartbeating(env):
    frame = hello()
    env["registry"].register(frame, 1000)
    env["store"].sessions.upsert(frame, 1000)

    assert env["client"].delete_session(("s1", "i1")) == "pi_session_live"
    assert env["store"].sessions.get("s1", "i1") is not None


def test_delete_session_reports_an_unknown_key(env):
    assert env["client"].delete_session(("s1", "i1")) == "unknown_session"


def test_delete_session_publishes_the_removal(env):
    _ended_session(env)
    subscription = env["client"].subscribe()

    env["client"].delete_session(("s1", "i1"))

    message = subscription.get(0.5)
    assert message is not None
    assert message.kind == "removed"
    assert message.key == ("s1", "i1")


def test_deleting_one_parent_instance_republishes_the_child(env):
    env["store"].sessions.upsert(hello("old"), 1000)
    env["store"].sessions.end("s1", "old", "bye", 1100)
    env["store"].sessions.upsert(hello("new"), 2000)
    env["store"].sessions.end("s1", "new", "bye", 2100)
    child = replace(hello("c1"), session_id="child", parent_session_id="s1")
    env["store"].sessions.upsert(child, 2200)
    env["store"].sessions.end("child", "c1", "bye", 2300)
    subscription = env["client"].subscribe()

    assert env["client"].delete_session(("s1", "new")) is None

    messages = []
    while True:
        message = subscription.get(0.2)
        if message is None:
            break
        messages.append(message)
    sessions = {message.key: message.summary for message in messages if message.kind == "session"}
    assert sessions[("child", "c1")].parent_session_id == "s1"
    assert sessions[("child", "c1")].parent_instance_id == "old"


def _hello_body():
    return {
        "protocol": 1,
        "type": "hello",
        "session_id": "s1",
        "instance_id": "i1",
        "session_file": None,
        "cwd": "/tmp",
        "name": "probe",
        "pid": 1,
        "model": {"provider": "mistral", "id": "mistral-small-latest"},
        "thinking_level": "high",
        "reason": "startup",
        "previous_session_id": None,
        "pi_version": None,
        "ext_version": "0.1.0",
    }


def _commands_poll_body(wait_ms=0):
    return {
        "protocol": 1,
        "type": "commands_poll",
        "session_id": "s1",
        "instance_id": "i1",
        "wait_ms": wait_ms,
    }


def _command_results_body(results):
    return {
        "protocol": 1,
        "type": "command_results",
        "session_id": "s1",
        "instance_id": "i1",
        "results": results,
    }


def test_sessions_live_first_then_last_seen_desc(env):
    store = env["store"]
    registry = env["registry"]
    store.sessions.upsert(hello(), 1000)
    store.sessions.upsert(replace(hello(), session_id="s2"), 2000)
    store.sessions.end("s2", "i1", "remote_off", 2000)
    store.sessions.upsert(replace(hello(), session_id="s3"), 1500)
    store.sessions.end("s3", "i1", "remote_off", 1500)
    registry.register(hello(), 1000)

    summaries = env["client"].sessions()
    assert [summary.session_id for summary in summaries] == ["s1", "s2", "s3"]
    assert summaries[0].live is True
    assert summaries[0].last_seen == 1000
    assert summaries[1].live is False
    assert summaries[2].live is False


def test_events_unknown_key_is_none(env):
    assert env["client"].events("missing", "i1") is None


def test_events_pages_through_all_stored_events(env):
    store = env["store"]
    store.sessions.upsert(hello(), 1000)
    events = tuple(
        Event(seq, seq * 1000, "state", {"state": "idle"})
        for seq in range(1, 451)
    )
    store.events.ingest(EventsFrame("s1", "i1", events), 1000)

    first = env["client"].events("s1", "i1", after_seq=0, limit=200)
    assert len(first.events) == 200
    assert first.next_after == 200
    assert first.has_more is True

    second = env["client"].events("s1", "i1", after_seq=first.next_after, limit=200)
    assert len(second.events) == 200
    assert second.next_after == 400
    assert second.has_more is True

    third = env["client"].events("s1", "i1", after_seq=second.next_after, limit=200)
    assert len(third.events) == 50
    assert third.next_after == 450
    assert third.has_more is False


def test_send_command_offline(env):
    command_id, error = env["client"].send_command(("s1", "i1"), "abort", {})
    assert command_id is None
    assert error == "pi_session_offline"


def test_send_command_rate_limited_on_11th(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    for _ in range(10):
        command_id, error = env["client"].send_command(("s1", "i1"), "abort", {})
        assert command_id is not None
        assert error is None
    command_id, error = env["client"].send_command(("s1", "i1"), "abort", {})
    assert command_id is None
    assert error == "rate_limited"


def test_send_command_unsupported_kind(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    command_id, error = env["client"].send_command(("s1", "i1"), "set_model", {})
    assert command_id is None
    assert error == "unsupported_command"


def test_poll_delivers_and_results_resolve_await_command(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    command_id, error = env["client"].send_command(("s1", "i1"), "abort", {})
    assert error is None

    poll = env["handler"].handle(
        "POST", "/v1/commands/poll", _commands_poll_body(), 1000
    )
    assert poll.status == 200
    assert poll.payload["commands"][0]["command_id"] == command_id
    assert poll.payload["commands"][0]["kind"] == "abort"

    result_body = _command_results_body([
        {"command_id": command_id, "ok": True, "error": None},
    ])
    assert env["handler"].handle(
        "POST", "/v1/command-results", result_body, 1000
    ).status == 200
    assert env["client"].await_command(command_id, 0.1) == CommandResult(command_id, True, None)
    assert env["store"].commands.get(command_id)["outcome"] == "done"


def test_audit_row_stores_a_digest_not_the_text(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    command_id, error = env["client"].send_command(
        ("s1", "i1"), "send_message", {"text": "secret-text"}
    )
    assert error is None
    row = env["store"].commands.get(command_id)
    assert row["outcome"] == "pending"
    assert len(row["args_digest"]) == 64
    assert row["args_digest"] != "secret-text"
    assert "secret-text" not in str(row)


def test_send_after_restart_does_not_reuse_stored_ids(tmp_path):
    path = str(tmp_path / "pi_remote.db")
    sent = []
    for _ in range(2):
        store = PiRemoteDB(path)
        registry = PresenceRegistry()
        bus = EventBus()
        registry.register(hello(), 1000)
        client = PiRemoteClient(store, registry, bus, CommandQueue(), RateLimiter(), lambda: 1000)
        command_id, error = client.send_command(("s1", "i1"), "abort", {})
        assert error is None
        sent.append(command_id)
        bus.close()
        store.close()
    assert sent[0] != sent[1]


def _upload_body():
    return {"data_url": "data:image/jpeg;base64," + base64.b64encode(b"jpeg").decode()}


def test_upload_attachment_stores_and_returns_identity(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    result, error = env["client"].upload_attachment("s1", _upload_body())
    assert error is None
    assert result["mime_type"] == "image/jpeg"
    assert result["size_bytes"] == 4
    row = env["store"].attachments.get(result["id"])
    assert row["session_id"] == "s1"
    assert row["data"] == b"jpeg"


def test_upload_attachment_unknown_session(env):
    assert env["client"].upload_attachment("nope", _upload_body()) == (None, "unknown_session")


def test_upload_attachment_accepts_an_ended_session(env):
    _ended_session(env)
    result, error = env["client"].upload_attachment("s1", _upload_body())
    assert error is None
    assert result is not None


def test_upload_attachment_typed_errors_store_nothing(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    assert env["client"].upload_attachment("s1", None) == (None, "invalid_body")
    assert env["client"].upload_attachment("s1", {"data_url": "nope"}) == (None, "invalid_attachment")
    assert _count(env["store"], "pi_attachments") == 0


def test_upload_attachment_rate_bucket_is_separate_from_sends(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    for _ in range(10):
        result, error = env["client"].upload_attachment("s1", _upload_body())
        assert error is None
        assert result is not None
    assert env["client"].upload_attachment("s1", _upload_body()) == (None, "rate_limited")
    command_id, error = env["client"].send_command(("s1", "i1"), "abort", {})
    assert error is None


def test_send_message_images_requires_a_live_session(env):
    env["store"].sessions.upsert(hello(), 1000)
    command_id, error = env["client"].send_command(
        ("s1", "i1"), "send_message_images", {"text": "look", "attachments": ["a1"]}
    )
    assert command_id is None
    assert error == "pi_session_offline"


def test_send_message_images_unknown_ref(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    command_id, error = env["client"].send_command(
        ("s1", "i1"), "send_message_images", {"text": "look", "attachments": ["missing"]}
    )
    assert command_id is None
    assert error == "attachment_not_found"


def test_send_message_images_cross_session_ref_is_not_found(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    attachment_id = env["store"].attachments.insert("s2", "image/jpeg", b"x", 1000)
    command_id, error = env["client"].send_command(
        ("s1", "i1"), "send_message_images", {"text": "look", "attachments": [attachment_id]}
    )
    assert command_id is None
    assert error == "attachment_not_found"


def test_send_message_images_valid_ref_delivers_args(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    attachment_id = env["store"].attachments.insert("s1", "image/jpeg", b"x", 1000)
    command_id, error = env["client"].send_command(
        ("s1", "i1"), "send_message_images", {"text": "look", "attachments": [attachment_id]}
    )
    assert error is None
    poll = env["handler"].handle("POST", "/v1/commands/poll", _commands_poll_body(), 1000)
    assert poll.status == 200
    command = poll.payload["commands"][0]
    assert command["kind"] == "send_message_images"
    assert command["args"] == {"text": "look", "attachments": [attachment_id]}


def test_send_message_images_bad_args_shape(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    for args in (
        {"text": "hi"},
        {"text": "hi", "attachments": []},
        {"text": "hi", "attachments": "no"},
        {"text": "hi", "attachments": [""]},
        {"text": "hi", "attachments": [f"a{i}" for i in range(9)]},
    ):
        command_id, error = env["client"].send_command(("s1", "i1"), "send_message_images", args)
        assert command_id is None
        assert error == "invalid_attachments"


def test_send_message_images_audit_digest_covers_refs(env):
    env["handler"].handle("POST", "/v1/hello", _hello_body(), 1000)
    attachment_id = env["store"].attachments.insert("s1", "image/jpeg", b"x", 1000)
    args = {"text": "look", "attachments": [attachment_id]}
    command_id, error = env["client"].send_command(("s1", "i1"), "send_message_images", args)
    assert error is None
    row = env["store"].commands.get(command_id)
    assert row["kind"] == "send_message_images"
    digest = hashlib.sha256(
        json.dumps(args, separators=(",", ":"), sort_keys=True).encode("utf-8")
    ).hexdigest()
    assert row["args_digest"] == digest
