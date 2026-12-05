package com.hpz.llmdockchat.feature.pi

import com.hpz.llmdockchat.data.model.PiCommandOutcome
import com.hpz.llmdockchat.data.model.Rejection

const val SHARE_SESSION_ENDED = "Session ended — image not attached"

fun outcomeMessage(outcome: PiCommandOutcome): String? = when (outcome) {
    PiCommandOutcome.Done -> null
    PiCommandOutcome.Pending -> "Sent — pi will pick it up"
    is PiCommandOutcome.Failed -> if (outcome.error == "attachment_fetch_failed") {
        "pi could not read the images — try again"
    } else {
        "pi could not run it (${outcome.error})"
    }
    is PiCommandOutcome.Rejected -> rejectionMessage(outcome.reason)
}

fun rejectionMessage(reason: Rejection): String = when (reason) {
    Rejection.OFFLINE -> "pi is offline"
    Rejection.RATE_LIMITED -> "Too many messages — wait a minute"
    Rejection.BUSY -> "The dashboard is busy — try again"
    Rejection.INVALID_TEXT -> "Message is empty or too long"
    Rejection.INVALID_ATTACHMENTS -> "Up to 8 images per message"
    Rejection.ATTACHMENT_NOT_FOUND -> "Image no longer available — attach it again"
    Rejection.ATTACHMENT_TOO_LARGE -> "Image is too large (max 4 MB)"
    Rejection.INVALID_ATTACHMENT -> "Image could not be read — use a JPEG, PNG or WebP picture"
    Rejection.INVALID_BODY -> "Invalid image upload"
    Rejection.UNKNOWN_SESSION -> "This session is no longer known to the dashboard"
    Rejection.OTHER -> "Could not send"
}

fun runEndLabel(outcome: String, runEndTs: Long, lastStopAt: Long?): String {
    if (lastStopAt != null && runEndTs - lastStopAt in 0L..30_000L) return "stopped"
    if (outcome.isBlank()) return "run ended"
    return when (outcome) {
        "completed" -> "run completed"
        "aborted" -> "aborted"
        "error" -> "error"
        else -> "run $outcome"
    }
}
