import re

SESSION_STREAM = re.compile(r"^/api/pi/sessions/([^/]+)/([^/]+)/stream$")


def get(handler, path):
    """The per-session stream for a non-cached scenario row.

    The cache scenario owns its own richer stream (transcript_http); this is
    the summary-and-heartbeat stream that lets any listed session open the
    session screen, which is what the attachment flows need.
    """
    match = SESSION_STREAM.match(path)
    if not match:
        return False
    stream(handler, match.group(1), match.group(2))
    return True


def stream(handler, session_id, instance_id):
    state = handler.server.state
    version, rows = state.snapshot()
    row = _session_row(rows, session_id, instance_id)
    if row is None:
        handler.respond(404, {"error": "unknown_session"})
        return
    handler.start_stream()
    handler.close_connection = True
    try:
        handler.send_frame("session", row)
        while True:
            with state.condition:
                changed = state.condition.wait_for(
                    lambda: state.version != version, timeout=2
                )
                next_version, rows = state.snapshot()
            if not changed:
                handler.heartbeat()
                continue
            current = _session_row(rows, session_id, instance_id)
            if current is None:
                handler.send_frame(
                    "session_removed",
                    {"session_id": session_id, "instance_id": instance_id},
                )
                return
            handler.send_frame("session", current)
            version = next_version
    except (BrokenPipeError, ConnectionResetError, OSError):
        return


def _session_row(rows, session_id, instance_id):
    return next(
        (row for row in rows
         if row["session_id"] == session_id and row["instance_id"] == instance_id),
        None,
    )
