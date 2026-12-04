import base64
import binascii
import re
import threading

UPLOAD_PATH = re.compile(r"^/api/pi/sessions/([^/]+)/attachments$")
MESSAGES_PATH = re.compile(r"^/api/pi/sessions/([^/]+)/([^/]+)/messages$")
ATTACHMENTS_RECORD = "/__fixture/attachments"
MESSAGES_RECORD = "/__fixture/messages"

# Mirrors of the dashboard's upload/message contract (pi_remote/api_json.py +
# client.py): the same mime set, the same 4 MiB decoded cap, the same typed
# codes, so an E2E run exercises the app against server-shaped failures.
ATTACHMENT_MIME_TYPES = {"image/jpeg", "image/png", "image/webp"}
MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024
MAX_ATTACHMENTS_PER_MESSAGE = 8
MAX_MESSAGE_TEXT = 32000
DATA_URL = re.compile(r"^data:([^;]+);base64,(.+)$", re.DOTALL)


class FixtureAttachmentState:
    """Every upload and message body the fixture has seen, for assertions."""

    def __init__(self):
        self.lock = threading.Lock()
        self.attachments = {}
        self.messages = []
        self._next = 0

    def record_upload(self, session_id, mime_type, size_bytes):
        with self.lock:
            self._next += 1
            attachment_id = "fixture-att-%d" % self._next
            self.attachments[attachment_id] = {
                "id": attachment_id,
                "session_id": session_id,
                "mime_type": mime_type,
                "size_bytes": size_bytes,
            }
            return attachment_id

    def record_message(self, body):
        with self.lock:
            self.messages.append(body)

    def attachment(self, attachment_id, session_id):
        with self.lock:
            row = self.attachments.get(attachment_id)
            return row if row is not None and row["session_id"] == session_id else None

    def snapshot(self):
        with self.lock:
            return {"attachments": list(self.attachments.values()), "messages": list(self.messages)}


def parse_upload(body):
    """The (mime_type, data) of a valid upload, or (None, error code)."""
    if not isinstance(body, dict):
        return None, "invalid_body"
    data_url = body.get("data_url")
    if not isinstance(data_url, str):
        return None, "invalid_body"
    match = DATA_URL.match(data_url)
    if not match:
        return None, "invalid_attachment"
    mime_type, encoded = match.group(1), match.group(2)
    if mime_type not in ATTACHMENT_MIME_TYPES:
        return None, "invalid_attachment"
    try:
        data = base64.b64decode(encoded, validate=True)
    except (binascii.Error, ValueError):
        return None, "invalid_attachment"
    if not data:
        return None, "invalid_attachment"
    if len(data) > MAX_ATTACHMENT_BYTES:
        return None, "attachment_too_large"
    return (mime_type, data), None


def parse_message(body):
    """The {text, attachments} args of a valid message, or (None, error code)."""
    if not isinstance(body, dict):
        return None, "invalid_body"
    attachments = body.get("attachments", [])
    if (
        not isinstance(attachments, list)
        or len(attachments) > MAX_ATTACHMENTS_PER_MESSAGE
        or any(not isinstance(item, str) or not item for item in attachments)
    ):
        return None, "invalid_attachments"
    text = body.get("text")
    if text is None:
        text = "" if attachments else None
    if not isinstance(text, str) or len(text) > MAX_MESSAGE_TEXT:
        return None, "invalid_text"
    if not attachments and not text.strip():
        return None, "invalid_text"
    return {"text": text, "attachments": list(attachments)}, None


def get(handler, path):
    if path in (ATTACHMENTS_RECORD, MESSAGES_RECORD):
        handler.respond(200, handler.server.state.attachments.snapshot())
        return True
    return False


def post(handler, path, body):
    state = handler.server.state
    upload = UPLOAD_PATH.match(path)
    if upload:
        _upload(handler, state, upload.group(1), body)
        return True
    messages = MESSAGES_PATH.match(path)
    if messages:
        _message(handler, state, messages.group(1), messages.group(2), body)
        return True
    return False


def _upload(handler, state, session_id, body):
    rows = state.snapshot()[1]
    if not any(row["session_id"] == session_id for row in rows):
        handler.respond(404, {"error": "unknown_session"})
        return
    parsed, error = parse_upload(body)
    if error is not None:
        handler.respond(400, {"error": error})
        return
    mime_type, data = parsed
    attachment_id = state.attachments.record_upload(session_id, mime_type, len(data))
    handler.respond(
        200,
        {"id": attachment_id, "mime_type": mime_type, "size_bytes": len(data)},
    )


def _message(handler, state, session_id, instance_id, body):
    # Body parse first, then liveness, then refs — the dashboard's order
    # (route parses the body, client.send_command checks the registry, then
    # _validate_image_refs), so a typed code means the same thing on both.
    args, error = parse_message(body)
    if error is not None:
        handler.respond(400, {"error": error})
        return
    rows = state.snapshot()[1]
    if not any(
        row["session_id"] == session_id and row["instance_id"] == instance_id
        for row in rows
    ):
        handler.respond(409, {"error": "pi_session_offline"})
        return
    for ref in args["attachments"]:
        if state.attachments.attachment(ref, session_id) is None:
            handler.respond(400, {"error": "attachment_not_found"})
            return
    state.attachments.record_message(args)
    handler.respond(200, {"command_id": "fixture-cmd-%d" % len(state.attachments.messages), "ok": True})
