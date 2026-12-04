package com.hpz.llmdockchat.core.net

import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Paths, never URLs — the host comes from [BaseUrl] at call time.
 * Only what the app needs today; later features add their own.
 */
object Endpoints {
    const val HEALTH = "/api/health"

    /** Used by sign-in; named here because the HTTP stack has to know about them. */
    const val AUTH_LOGIN = "/api/auth/login"
    const val AUTH_SESSION = "/api/auth/session"

    /** Authenticated, unlike the two above — it is a probe, not a way in. */
    const val AUTH_VERIFY = "/api/auth/verify"

    /** The conversation list and its deletes. */
    const val CONVERSATIONS = "/api/chat/conversations"
    const val CONVERSATIONS_DELETE_BATCH = "/api/chat/conversations/delete"
    fun conversation(id: String): String = "/api/chat/conversations/$id"

    /** Sending a turn, stopping it, and reattaching to it. */
    fun conversationMessages(id: String): String = "${conversation(id)}/messages"
    fun conversationMessage(id: String, messageId: String): String = "${conversation(id)}/messages/$messageId"
    fun cancelActiveRun(id: String): String = "${conversation(id)}/cancel-active-run"
    fun runStream(runId: String): String = "/api/chat/runs/$runId/stream"

    /** Sources for the new-chat sheet's model/prompt/tools rows. */
    const val SERVICES = "/api/services"
    const val PROMPTS = "/api/chat/prompts"
    const val MCP_SERVERS = "/api/chat/mcp-servers"

    /** A snapshot, then deltas as containers start/stop. */
    const val SERVICES_STREAM = "/api/services/stream"

    const val PI_SESSIONS_STREAM = "/api/pi/sessions/stream"

    fun piSession(sessionId: String, instanceId: String): String =
        "/api/pi/sessions/${encodePathSegment(sessionId)}/${encodePathSegment(instanceId)}"

    fun piSessionStream(sessionId: String, instanceId: String): String =
        "${piSession(sessionId, instanceId)}/stream"

    fun piSessionMessages(sessionId: String, instanceId: String): String =
        "${piSession(sessionId, instanceId)}/messages"

    /** One image per request — the id it returns is what a message references. */
    fun piSessionAttachments(sessionId: String): String =
        "/api/pi/sessions/${encodePathSegment(sessionId)}/attachments"

    fun piSessionAbort(sessionId: String, instanceId: String): String =
        "${piSession(sessionId, instanceId)}/abort"

    /** The stored config for one service. 404 when Docker knows the
     * container but `services.json` does not. */
    fun serviceDetail(name: String): String = "/api/services/$name"

    /** The only two mutating service calls this app makes. */
    fun serviceStart(name: String): String = "/api/services/$name/start"
    fun serviceStop(name: String): String = "/api/services/$name/stop"

    /** One `data:` frame per tick, no `type` envelope. */
    const val GPU_STREAM = "/api/gpu/stream"

    /** Typed SSE frames (`snapshot_start`/`log`/`snapshot_end`/`stream_end`/`error`). */
    fun serviceLogsStream(name: String): String = "${serviceDetail(name)}/logs/stream"

    /** The one-shot fallback JSON blob, used when the stream cannot be established. */
    fun serviceLogs(name: String): String = "${serviceDetail(name)}/logs"

    /** Read-only from the phone — editing the curated list is desktop Tools-page work. */
    const val OPENROUTER_MODELS_SETTINGS = "/api/chat/settings/openrouter-models"

    const val PROVIDER_MODELS = "/api/chat/providers/models"

    /**
     * Requests that establish a session, and so cannot depend on one.
     *
     * Neither login route is decorated with `require_auth` in
     * `dashboard/routes/system.py`: `/api/auth/login` authenticates with an
     * `X-TOTP-Code` header and `/api/auth/session` with the dashboard password
     * as its bearer. Attaching a session token to them, requiring one before
     * they may be sent, or re-authenticating when one comes back 401 would each
     * make signing in impossible.
     */
    fun establishesSession(request: Request): Boolean {
        val path = request.url.encodedPath.trimEnd('/')
        return when {
            request.method == "GET" && path.endsWith(HEALTH) -> true
            request.method == "POST" && path.endsWith(AUTH_LOGIN) -> true
            request.method == "POST" && path.endsWith(AUTH_SESSION) -> true
            else -> false
        }
    }
}

private fun encodePathSegment(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
