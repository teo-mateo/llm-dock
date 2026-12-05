from typing import Any, Callable, Dict, List, Mapping, Optional, Tuple

from .api_json import MAX_ATTACHMENTS_PER_MESSAGE, parse_attachment_body
from .bus import BusMessage, EventBus, SessionKey, Subscription
from .command_queue import CommandQueue
from .commands import CommandResult
from .limits import UPLOAD_BUCKET_MAX, RateLimiter
from .publishing import bus_publisher, publish_children
from .read_model import (
    EventPage,
    SessionSummary,
    clamp_limit,
    event_page,
    resolve_parent,
    session_summary,
)
from .registry import PresenceRegistry
from .store import PiRemoteDB

SUPPORTED_COMMANDS = frozenset(
    {"send_message", "send_message_images", "abort", "answer_prompt"}
)


class PiRemoteClient:
    def __init__(
        self,
        store: PiRemoteDB,
        registry: PresenceRegistry,
        bus: EventBus,
        queue: CommandQueue,
        limiter: RateLimiter,
        clock: Callable[[], int],
    ) -> None:
        self.store = store
        self.registry = registry
        self.bus = bus
        self.queue = queue
        self.limiter = limiter
        self.upload_limiter = RateLimiter(max_events=UPLOAD_BUCKET_MAX)
        self.clock = clock

    def subscribe(self, key: Optional[SessionKey] = None) -> Subscription:
        return self.bus.subscribe(key)

    def session(self, key: SessionKey) -> Optional[SessionSummary]:
        row = self.store.sessions.get(key[0], key[1])
        if row is None:
            return None
        presence = self.registry.get(key[0], key[1], self.clock())
        prompts = self.store.prompts.open_for(key[0], key[1])
        parents = resolve_parent(self.store.sessions.list())
        return session_summary(row, presence, prompts, parents)

    def sessions(self) -> List[SessionSummary]:
        now = self.clock()
        grouped = self.store.prompts.open_by_session()
        rows = self.store.sessions.list()
        parents = resolve_parent(rows)
        summaries = [
            session_summary(
                row,
                self.registry.get(row["session_id"], row["instance_id"], now),
                grouped.get((row["session_id"], row["instance_id"]), []),
                parents,
            )
            for row in rows
        ]
        return sorted(summaries, key=lambda summary: (not summary.live, -summary.last_seen))

    def events(
        self,
        session_id: str,
        instance_id: str,
        after_seq: int = 0,
        limit: Optional[int] = None,
    ) -> Optional[EventPage]:
        if self.store.sessions.get(session_id, instance_id) is None:
            return None
        page_limit = clamp_limit(limit)
        rows = self.store.events.page(session_id, instance_id, after_seq, page_limit)
        return event_page(rows, after_seq, page_limit)

    def delete_session(self, key: SessionKey) -> Optional[str]:
        """Drops the captured session, or returns the reason it could not be dropped.

        A session the extension is still heartbeating for is refused: the next
        hello re-inserts the row, so accepting the delete would only hide a
        session that is about to reappear.
        """
        now = self.clock()
        if self.registry.get(key[0], key[1], now) is not None:
            return "pi_session_live"
        if self.store.sessions.get(key[0], key[1]) is None:
            return "unknown_session"
        pending = self.queue.drop_key(key)
        self.store.commands.drop([command.command_id for command in pending], now)
        self.store.attachments.purge_for_session(key[0])
        self.store.sessions.delete(key[0], key[1])
        self.bus.publish(BusMessage("removed", key))
        publish_children(self.store, self.registry, bus_publisher(self.bus), key[0], now)
        return None

    def upload_attachment(
        self, session_id: str, body: Any
    ) -> Tuple[Optional[Dict[str, Any]], Optional[str]]:
        now = self.clock()
        if not self.store.sessions.exists(session_id):
            return None, "unknown_session"
        if not self.upload_limiter.allow(session_id, now):
            return None, "rate_limited"
        attachment, error = parse_attachment_body(body)
        if error is not None:
            return None, error
        attachment_id = self.store.attachments.insert(
            session_id, attachment.mime_type, attachment.data, now
        )
        return (
            {
                "id": attachment_id,
                "mime_type": attachment.mime_type,
                "size_bytes": len(attachment.data),
            },
            None,
        )

    def _validate_image_refs(
        self, key: SessionKey, args: Mapping[str, Any]
    ) -> Optional[str]:
        attachments = args.get("attachments")
        if (
            not isinstance(attachments, list)
            or not attachments
            or len(attachments) > MAX_ATTACHMENTS_PER_MESSAGE
            or any(not isinstance(item, str) or not item for item in attachments)
        ):
            return "invalid_attachments"
        for attachment_id in attachments:
            row = self.store.attachments.get(attachment_id)
            if row is None or row["session_id"] != key[0]:
                return "attachment_not_found"
        return None

    def send_command(
        self, key: SessionKey, kind: str, args: Mapping[str, Any]
    ) -> Tuple[Optional[str], Optional[str]]:
        now = self.clock()
        if self.registry.get(key[0], key[1], now) is None:
            return None, "pi_session_offline"
        if kind not in SUPPORTED_COMMANDS:
            return None, "unsupported_command"
        if kind == "send_message_images":
            ref_error = self._validate_image_refs(key, args)
            if ref_error is not None:
                return None, ref_error
        if not self.limiter.allow(key, now):
            return None, "rate_limited"
        command = self.queue.enqueue(key, kind, args, now)
        if command is None:
            return None, "queue_full"
        self.store.commands.record(command, key)
        return command.command_id, None

    def await_command(self, command_id: str, timeout_s: float) -> Optional[CommandResult]:
        return self.queue.wait_result(command_id, timeout_s)
