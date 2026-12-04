import base64
import binascii
from dataclasses import asdict, dataclass, field
from typing import Any, Dict, List, Mapping, Optional, Tuple

from .limits import MAX_ATTACHMENTS_PER_MESSAGE
from .read_model import EventPage, SessionSummary

MAX_MESSAGE_TEXT = 32000
MAX_ATTACHMENT_BYTES = 4 * 1024 * 1024
ATTACHMENT_TTL_MS = 24 * 60 * 60 * 1000
ATTACHMENT_MIME_TYPES = frozenset({"image/jpeg", "image/png", "image/webp"})

_DATA_URL_PREFIX = "data:"
_DATA_URL_BASE64_MARKER = ";base64,"


@dataclass(frozen=True)
class MessageBody:
    text: str
    attachments: List[str] = field(default_factory=list)


@dataclass(frozen=True)
class AttachmentBody:
    mime_type: str
    data: bytes


def summary_json(summary: SessionSummary) -> Dict[str, Any]:
    return asdict(summary)


def page_json(page: EventPage) -> Dict[str, Any]:
    return {
        "events": [asdict(event) for event in page.events],
        "next_after": page.next_after,
        "has_more": page.has_more,
    }


def parse_message_body(body: Any) -> Tuple[Optional[MessageBody], Optional[str]]:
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
    return MessageBody(text=text, attachments=list(attachments)), None


def parse_attachment_body(body: Any) -> Tuple[Optional[AttachmentBody], Optional[str]]:
    if not isinstance(body, dict):
        return None, "invalid_body"
    data_url = body.get("data_url")
    if data_url is None:
        return None, "invalid_body"
    if not isinstance(data_url, str) or _DATA_URL_BASE64_MARKER not in data_url:
        return None, "invalid_attachment"
    header, _, encoded = data_url.partition(_DATA_URL_BASE64_MARKER)
    if not header.startswith(_DATA_URL_PREFIX) or not encoded:
        return None, "invalid_attachment"
    mime_type = header[len(_DATA_URL_PREFIX):]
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
    return AttachmentBody(mime_type=mime_type, data=data), None


def parse_paging(
    args: Mapping[str, str],
) -> Tuple[Optional[int], Optional[int], Optional[str]]:
    after_seq = 0
    raw_after = args.get("after")
    if raw_after is not None:
        try:
            after_seq = int(raw_after)
        except (TypeError, ValueError):
            return None, None, "invalid_paging"
        if after_seq < 0:
            return None, None, "invalid_paging"

    limit = None
    raw_limit = args.get("limit")
    if raw_limit is not None:
        try:
            limit = int(raw_limit)
        except (TypeError, ValueError):
            return None, None, "invalid_paging"
        if limit < 1:
            return None, None, "invalid_paging"

    return after_seq, limit, None
