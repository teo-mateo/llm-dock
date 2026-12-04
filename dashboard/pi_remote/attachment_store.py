import uuid
from typing import Any, Dict, List, Optional, Sequence


class AttachmentStore:
    def __init__(self, db) -> None:
        self.db = db

    def insert(self, session_id: str, mime_type: str, data: bytes, now: int) -> str:
        attachment_id = uuid.uuid4().hex
        with self.db._connection() as conn:
            conn.execute(
                """INSERT INTO pi_attachments (
                    id, session_id, mime_type, data, size_bytes, created_at
                ) VALUES (?, ?, ?, ?, ?, ?)""",
                (attachment_id, session_id, mime_type, data, len(data), now),
            )
        return attachment_id

    def get(self, attachment_id: str) -> Optional[Dict[str, Any]]:
        with self.db._connection() as conn:
            row = conn.execute(
                "SELECT * FROM pi_attachments WHERE id = ?",
                (attachment_id,),
            ).fetchone()
        return dict(row) if row is not None else None

    def get_many(self, attachment_ids: Sequence[str]) -> List[Dict[str, Any]]:
        ids = list(attachment_ids)
        if not ids:
            return []
        placeholders = ",".join("?" for _ in ids)
        with self.db._connection() as conn:
            rows = conn.execute(
                f"SELECT * FROM pi_attachments WHERE id IN ({placeholders})",
                ids,
            ).fetchall()
        return [dict(row) for row in rows]

    def purge_expired(self, cutoff: int) -> int:
        with self.db._connection() as conn:
            cursor = conn.execute(
                "DELETE FROM pi_attachments WHERE created_at < ?",
                (cutoff,),
            )
            return cursor.rowcount

    def purge_for_session(self, session_id: str) -> int:
        with self.db._connection() as conn:
            cursor = conn.execute(
                "DELETE FROM pi_attachments WHERE session_id = ?",
                (session_id,),
            )
            return cursor.rowcount