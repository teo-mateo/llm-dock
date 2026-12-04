import base64
from dataclasses import fields

from pi_remote.api_json import (
    MAX_ATTACHMENT_BYTES,
    MAX_MESSAGE_TEXT,
    AttachmentBody,
    MessageBody,
    page_json,
    parse_attachment_body,
    parse_message_body,
    parse_paging,
    summary_json,
)
from pi_remote.read_model import EventPage, EventView, SessionSummary


def _summary():
    return SessionSummary(
        session_id="s1",
        instance_id="i1",
        name="probe",
        cwd="/tmp",
        model="mistral/mistral-small-latest",
        thinking_level="high",
        first_seen=1000,
        last_seen=2000,
        ended_at=None,
        end_reason=None,
        live=True,
        state="idle",
        context_percent=10.0,
        parent_session_id=None,
        parent_instance_id=None,
        project="tmp",
    )


def test_summary_json_keys_are_field_names():
    payload = summary_json(_summary())
    assert set(payload) == {field.name for field in fields(SessionSummary)}
    assert payload["session_id"] == "s1"
    assert payload["live"] is True


def test_page_json_shape():
    page = EventPage(
        events=[EventView(1, "state", 1000, {"state": "idle"})],
        next_after=1,
        has_more=False,
    )
    assert page_json(page) == {
        "events": [{"seq": 1, "type": "state", "ts": 1000, "payload": {"state": "idle"}}],
        "next_after": 1,
        "has_more": False,
    }


def test_parse_paging_defaults():
    assert parse_paging({}) == (0, None, None)
    assert parse_paging({"after": "3"}) == (3, None, None)
    assert parse_paging({"limit": "50"}) == (0, 50, None)


def test_parse_paging_rejects_negative_and_non_int():
    assert parse_paging({"after": "-1"}) == (None, None, "invalid_paging")
    assert parse_paging({"after": "abc"}) == (None, None, "invalid_paging")
    assert parse_paging({"after": "1.5"}) == (None, None, "invalid_paging")
    assert parse_paging({"limit": "-1"}) == (None, None, "invalid_paging")
    assert parse_paging({"limit": "abc"}) == (None, None, "invalid_paging")


def test_parse_paging_rejects_zero_limit():
    assert parse_paging({"limit": "0"}) == (None, None, "invalid_paging")


def test_message_body_valid():
    assert parse_message_body({"text": "hello"}) == (MessageBody("hello"), None)
    assert parse_message_body({"text": "  hello  "}) == (MessageBody("  hello  "), None)
    assert parse_message_body({"text": "x" * MAX_MESSAGE_TEXT}) == (MessageBody("x" * MAX_MESSAGE_TEXT), None)


def test_message_body_image_only_valid():
    assert parse_message_body({"text": "", "attachments": ["a1", "a2"]}) == (
        MessageBody("", ["a1", "a2"]), None)
    assert parse_message_body({"attachments": ["a1"]}) == (MessageBody("", ["a1"]), None)


def test_message_body_empty_attachments_is_text_only():
    assert parse_message_body({"text": "hi", "attachments": []}) == (MessageBody("hi"), None)


def test_message_body_attachment_shape_violations():
    assert parse_message_body({"text": "hi", "attachments": "no"}) == (None, "invalid_attachments")
    assert parse_message_body({"text": "hi", "attachments": None}) == (None, "invalid_attachments")
    assert parse_message_body({"text": "hi", "attachments": [""]}) == (None, "invalid_attachments")
    assert parse_message_body({"text": "hi", "attachments": [1]}) == (None, "invalid_attachments")
    assert parse_message_body(
        {"text": "hi", "attachments": [f"a{i}" for i in range(9)]}
    ) == (None, "invalid_attachments")
    eight = parse_message_body(
        {"text": "hi", "attachments": [f"a{i}" for i in range(8)]}
    )[0]
    assert eight.attachments == [f"a{i}" for i in range(8)]


def test_message_body_text_cap_applies_with_refs():
    assert parse_message_body(
        {"text": "x" * (MAX_MESSAGE_TEXT + 1), "attachments": ["a1"]}
    ) == (None, "invalid_text")


def test_attachment_body_valid():
    encoded = base64.b64encode(b"jpeg-bytes").decode()
    assert parse_attachment_body({"data_url": f"data:image/jpeg;base64,{encoded}"}) == (
        AttachmentBody("image/jpeg", b"jpeg-bytes"), None)
    assert parse_attachment_body(
        {"data_url": f"data:image/png;base64,{encoded}"}
    )[0].mime_type == "image/png"
    assert parse_attachment_body(
        {"data_url": f"data:image/webp;base64,{encoded}"}
    )[0].mime_type == "image/webp"


def test_attachment_body_missing_is_invalid_body():
    assert parse_attachment_body(None) == (None, "invalid_body")
    assert parse_attachment_body([]) == (None, "invalid_body")
    assert parse_attachment_body({}) == (None, "invalid_body")
    assert parse_attachment_body({"data_url": None}) == (None, "invalid_body")


def test_attachment_body_invalid_shape():
    encoded = base64.b64encode(b"x").decode()
    assert parse_attachment_body({"data_url": 5}) == (None, "invalid_attachment")
    assert parse_attachment_body({"data_url": "not-a-data-url"}) == (None, "invalid_attachment")
    assert parse_attachment_body(
        {"data_url": f"data:image/gif;base64,{encoded}"}
    ) == (None, "invalid_attachment")
    assert parse_attachment_body(
        {"data_url": f"data:image/jpeg;base64,{encoded}!"}
    ) == (None, "invalid_attachment")
    assert parse_attachment_body({"data_url": "data:image/jpeg;base64,"}) == (
        None, "invalid_attachment")


def test_attachment_body_too_large():
    encoded = base64.b64encode(b"x" * (MAX_ATTACHMENT_BYTES + 1)).decode()
    assert parse_attachment_body(
        {"data_url": f"data:image/jpeg;base64,{encoded}"}
    ) == (None, "attachment_too_large")


def test_message_body_empty_and_whitespace_invalid():
    assert parse_message_body({"text": ""}) == (None, "invalid_text")
    assert parse_message_body({"text": "   "}) == (None, "invalid_text")


def test_message_body_over_long_invalid():
    assert parse_message_body({"text": "x" * (MAX_MESSAGE_TEXT + 1)}) == (None, "invalid_text")


def test_message_body_non_string_invalid():
    assert parse_message_body({"text": 123}) == (None, "invalid_text")
    assert parse_message_body({"text": None}) == (None, "invalid_text")
    assert parse_message_body({}) == (None, "invalid_text")


def test_message_body_non_object_invalid():
    assert parse_message_body(None) == (None, "invalid_body")
    assert parse_message_body([]) == (None, "invalid_body")
    assert parse_message_body("text") == (None, "invalid_body")
