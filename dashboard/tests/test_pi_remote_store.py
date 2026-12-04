import sqlite3
from dataclasses import replace

from pi_remote.api_json import ATTACHMENT_TTL_MS
from pi_remote.events import Event, EventsFrame
from pi_remote.frames import HelloFrame, ModelRef
from pi_remote.schema import SCHEMA_SQL
from pi_remote.event_store import RETENTION_MS
from pi_remote.store import PiRemoteDB


def hello(instance_id="i1", reason="startup", name="probe", parent_session_id=None):
    return HelloFrame(
        session_id="s1",
        instance_id=instance_id,
        session_file="/tmp/s1.jsonl",
        cwd="/tmp",
        name=name,
        pid=42,
        model=ModelRef(provider="mistral", id="mistral-small-latest"),
        thinking_level="high",
        reason=reason,
        previous_session_id=None,
        parent_session_id=parent_session_id,
        pi_version="1.0.4",
        ext_version="0.1.0",
    )


def test_hello_upserts_and_preserves_first_seen(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    first = store.sessions.get("s1", "i1")
    assert first["first_seen"] == 1000
    assert first["last_seen"] == 1000
    assert first["model_provider"] == "mistral"
    assert first["ended_at"] is None

    store.sessions.upsert(hello(reason="resume", name="renamed"), 2000)
    second = store.sessions.get("s1", "i1")
    assert second["first_seen"] == 1000
    assert second["last_seen"] == 2000
    assert second["reason"] == "resume"
    assert second["name"] == "renamed"
    assert len(store.sessions.list()) == 1
    store.close()


def test_heartbeat_touch_and_bye_end(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    assert store.sessions.touch("s1", "i1", 2000) is True
    assert store.sessions.get("s1", "i1")["last_seen"] == 2000
    assert store.sessions.end("s1", "i1", "remote_off", 3000) is True
    row = store.sessions.get("s1", "i1")
    assert row["ended_at"] == 3000
    assert row["end_reason"] == "remote_off"
    assert store.sessions.touch("s1", "i1", 4000) is False
    assert store.sessions.end("s1", "i1", "shutdown", 5000) is False
    store.close()


def test_rehello_clears_ended_state(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.sessions.end("s1", "i1", "shutdown", 2000)
    store.sessions.upsert(hello(), 3000)
    row = store.sessions.get("s1", "i1")
    assert row["ended_at"] is None
    assert row["end_reason"] is None
    assert row["first_seen"] == 1000
    assert row["last_seen"] == 3000
    store.close()


def test_two_instances_one_session(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.sessions.upsert(replace(hello(), instance_id="i2"), 1000)
    assert len(store.sessions.list()) == 2
    store.close()


def test_end_open_sessions_closes_leftovers(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.sessions.upsert(replace(hello(), instance_id="i2"), 1000)
    assert store.sessions.end_open("dashboard_restart", 2000) == 2
    assert store.sessions.end_open("dashboard_restart", 3000) == 0
    rows = store.sessions.list()
    assert all(row["ended_at"] == 2000 for row in rows)
    assert all(row["end_reason"] == "dashboard_restart" for row in rows)
    store.close()



def events_frame(events):
    return EventsFrame(session_id="s1", instance_id="i1", events=tuple(events))


def test_events_round_trip_and_first_copy_wins(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.events.ingest(
        events_frame([
            Event(1, 1000, "state", {"state": "idle"}),
            Event(2, 1000, "user_message", {"text": "hi", "image_count": 0, "origin": "terminal"}),
            Event(2, 1000, "user_message", {"text": "second", "image_count": 0, "origin": "terminal"}),
        ]),
        1000,
    )
    rows = store.events.stored("s1", "i1")
    assert [row.seq for row in rows] == [1, 2]
    assert rows[1].payload["text"] == "hi"
    assert store.events.acked_seq("s1", "i1") == 2
    assert [row.seq for row in store.events.stored("s1", "i1", after_seq=1)] == [2]
    store.close()


def test_event_stream_survives_reopen(tmp_path):
    db_path = str(tmp_path / "pi_remote.db")
    store = PiRemoteDB(db_path)
    store.sessions.upsert(hello(), 1000)
    store.events.ingest(events_frame([Event(5, 1000, "state", {"state": "idle"})]), 1000)
    assert store.events.acked_seq("s1", "i1") == 5
    store.close()

    reopened = PiRemoteDB(db_path)
    assert reopened.events.acked_seq("s1", "i1") == 5
    reopened.close()


def test_purge_keeps_events_inside_the_retention_window(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.events.ingest(events_frame([Event(1, 1000, "state", {"state": "idle"})]), 1000)
    now = 1000 + RETENTION_MS + 1
    store.events.ingest(events_frame([Event(2, now, "state", {"state": "idle"})]), now)
    assert store.events.purge_old(now) == 1
    assert [row.seq for row in store.events.stored("s1", "i1")] == [2]
    store.close()

def test_old_session_schema_is_migrated(tmp_path):
    db_path = str(tmp_path / "pi_remote.db")
    old = SCHEMA_SQL.replace(
        "    acked_seq           INTEGER NOT NULL DEFAULT 0,\n", ""
    ).replace("    gap_from     INTEGER,\n", "").replace("    gap_to       INTEGER,\n", "")
    old = old.replace("    parent_session_id   TEXT,\n", "")
    connection = sqlite3.connect(db_path)
    connection.executescript(old)
    connection.execute(
        """INSERT INTO pi_sessions
           (session_id, instance_id, cwd, pid, reason, ext_version, first_seen, last_seen)
           VALUES ('s0', 'i0', '/tmp', 1, 'startup', '0.1.0', 1, 1)"""
    )
    connection.commit()
    connection.close()

    store = PiRemoteDB(db_path)
    assert store.sessions.get("s0", "i0")["parent_session_id"] is None
    store.close()
    connection = sqlite3.connect(db_path)
    session_columns = {row[1] for row in connection.execute("PRAGMA table_info(pi_sessions)")}
    event_columns = {row[1] for row in connection.execute("PRAGMA table_info(pi_events)")}
    connection.close()
    assert "acked_seq" in session_columns
    assert "parent_session_id" in session_columns
    assert {"gap_from", "gap_to"} <= event_columns


def test_events_page_returns_after_seq_in_order_with_ts(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.events.ingest(
        events_frame([
            Event(1, 1000, "state", {"state": "idle"}),
            Event(2, 2000, "state", {"state": "working"}),
            Event(3, 3000, "state", {"state": "idle"}),
        ]),
        3000,
    )
    rows = store.events.page("s1", "i1", after_seq=1, limit=10)
    assert [row.seq for row in rows] == [2, 3]
    assert [row.ts for row in rows] == [2000, 3000]
    assert rows[0].type == "state"
    assert rows[0].payload == {"state": "working"}
    store.close()


def test_events_page_fetches_limit_plus_one(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    store.events.ingest(
        events_frame([
            Event(1, 1000, "state", {"state": "idle"}),
            Event(2, 2000, "state", {"state": "idle"}),
            Event(3, 3000, "state", {"state": "idle"}),
            Event(4, 4000, "state", {"state": "idle"}),
        ]),
        4000,
    )
    rows = store.events.page("s1", "i1", after_seq=0, limit=2)
    assert [row.seq for row in rows] == [1, 2, 3]
    store.close()


def test_ingest_reports_only_inserted_rows(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(), 1000)
    result = store.events.ingest(
        events_frame([
            Event(1, 1000, "state", {"state": "idle"}),
            Event(2, 1000, "state", {"state": "working"}),
            Event(2, 1000, "state", {"state": "idle"}),
        ]),
        1000,
    )
    assert result.acked_seq == 2
    assert [event.seq for event in result.inserted] == [1, 2]
    assert result.inserted[1].payload == {"state": "working"}

    duplicate = store.events.ingest(
        events_frame([
            Event(1, 1000, "state", {"state": "idle"}),
            Event(2, 1000, "state", {"state": "working"}),
        ]),
        1000,
    )
    assert duplicate.acked_seq == 2
    assert duplicate.inserted == ()
    store.close()


def test_parent_session_id_is_stored_and_overwritten(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    store.sessions.upsert(hello(parent_session_id="root"), 1000)
    assert store.sessions.get("s1", "i1")["parent_session_id"] == "root"

    store.sessions.upsert(hello(parent_session_id="other"), 2000)
    assert store.sessions.get("s1", "i1")["parent_session_id"] == "other"

    store.sessions.upsert(hello(), 3000)
    assert store.sessions.get("s1", "i1")["parent_session_id"] is None
    store.close()


def test_attachment_roundtrip(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    attachment_id = store.attachments.insert("s1", "image/jpeg", b"\xff\xd8fake", 1000)
    row = store.attachments.get(attachment_id)
    assert row["session_id"] == "s1"
    assert row["mime_type"] == "image/jpeg"
    assert row["data"] == b"\xff\xd8fake"
    assert row["size_bytes"] == 6
    assert row["created_at"] == 1000
    assert store.attachments.get("missing") is None
    store.close()


def test_attachment_get_many_skips_missing_and_empty(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    first = store.attachments.insert("s1", "image/jpeg", b"a", 1000)
    second = store.attachments.insert("s1", "image/png", b"bb", 1001)
    rows = store.attachments.get_many([first, "missing", second])
    assert sorted(row["id"] for row in rows) == sorted([first, second])
    assert store.attachments.get_many([]) == []
    store.close()


def test_attachment_purge_expired_boundary(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    attachment_id = store.attachments.insert("s1", "image/jpeg", b"a", 1000)
    assert store.attachments.purge_expired(1000) == 0
    assert store.attachments.get(attachment_id) is not None
    assert store.attachments.purge_expired(1000 + ATTACHMENT_TTL_MS) == 1
    assert store.attachments.get(attachment_id) is None
    store.close()


def test_attachment_purge_for_session(tmp_path):
    store = PiRemoteDB(str(tmp_path / "pi_remote.db"))
    first = store.attachments.insert("s1", "image/jpeg", b"a", 1000)
    store.attachments.insert("s1", "image/jpeg", b"b", 1001)
    other = store.attachments.insert("s2", "image/jpeg", b"c", 1002)
    assert store.attachments.purge_for_session("s1") == 2
    assert store.attachments.get(first) is None
    assert store.attachments.get(other) is not None
    store.close()
