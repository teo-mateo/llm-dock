package com.hpz.llmdockchat.feature.pi

import com.hpz.llmdockchat.data.model.PiCommandOutcome
import com.hpz.llmdockchat.data.model.Rejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PiCommandTextsTest {

    @Test
    fun `pending message matches the web`() {
        assertEquals(
            "Sent — pi will pick it up",
            outcomeMessage(PiCommandOutcome.Pending),
        )
    }

    @Test
    fun `done has no message`() {
        assertNull(outcomeMessage(PiCommandOutcome.Done))
    }

    @Test
    fun `failed includes the error`() {
        assertEquals(
            "pi could not run it (no model)",
            outcomeMessage(PiCommandOutcome.Failed("no model")),
        )
    }

    @Test
    fun `offline matches the web`() {
        assertEquals(
            "pi is offline",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.OFFLINE)),
        )
    }

    @Test
    fun `rate limited matches the web`() {
        assertEquals(
            "Too many messages — wait a minute",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.RATE_LIMITED)),
        )
    }

    @Test
    fun `busy matches the web`() {
        assertEquals(
            "The dashboard is busy — try again",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.BUSY)),
        )
    }

    @Test
    fun `invalid text matches the web`() {
        assertEquals(
            "Message is empty or too long",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.INVALID_TEXT)),
        )
    }

    @Test
    fun `other matches the web`() {
        assertEquals(
            "Could not send",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.OTHER)),
        )
    }

    @Test
    fun `invalid attachments names the cap`() {
        assertEquals(
            "Up to 8 images per message",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.INVALID_ATTACHMENTS)),
        )
    }

    @Test
    fun `attachment not found asks for a re-attach`() {
        assertEquals(
            "Image no longer available — attach it again",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.ATTACHMENT_NOT_FOUND)),
        )
    }

    @Test
    fun `attachment too large names the cap`() {
        assertEquals(
            "Image is too large (max 4 MB)",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.ATTACHMENT_TOO_LARGE)),
        )
    }

    @Test
    fun `invalid attachment names the accepted formats`() {
        assertEquals(
            "Image could not be read — use a JPEG, PNG or WebP picture",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.INVALID_ATTACHMENT)),
        )
    }

    @Test
    fun `invalid body is a named upload failure`() {
        assertEquals(
            "Invalid image upload",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.INVALID_BODY)),
        )
    }

    @Test
    fun `unknown session is a named rejection`() {
        assertEquals(
            "This session is no longer known to the dashboard",
            outcomeMessage(PiCommandOutcome.Rejected(Rejection.UNKNOWN_SESSION)),
        )
    }

    @Test
    fun `attachment fetch failure is not a raw code dump`() {
        assertEquals(
            "pi could not read the images — try again",
            outcomeMessage(PiCommandOutcome.Failed("attachment_fetch_failed")),
        )
    }

    @Test
    fun `other command errors keep the generic line`() {
        assertEquals(
            "pi could not run it (invalid_args)",
            outcomeMessage(PiCommandOutcome.Failed("invalid_args")),
        )
    }

    @Test
    fun `stopped within 30 s`() {
        assertEquals("stopped", runEndLabel("error", 1000, 1000))
        assertEquals("stopped", runEndLabel("error", 31_000, 1000))
    }

    @Test
    fun `not stopped after 30 s`() {
        assertEquals("error", runEndLabel("error", 31_001, 1000))
        assertEquals("error", runEndLabel("error", 999, 1000))
    }

    @Test
    fun `no stop`() {
        assertEquals("run completed", runEndLabel("completed", 1000, null))
        assertEquals("aborted", runEndLabel("aborted", 1000, null))
        assertEquals("error", runEndLabel("error", 1000, null))
    }
}
