package com.hpz.llmdockchat.feature.pi

import com.hpz.llmdockchat.data.model.PiSession
import com.hpz.llmdockchat.data.model.PiSessionKey
import com.hpz.llmdockchat.data.model.PiState
import com.hpz.llmdockchat.feature.pi.transcript.PiTranscript
import org.junit.Assert.assertEquals
import org.junit.Test

class PiShareIngestTest {
    @Test
    fun `a live connected session stages the share`() {
        assertEquals(
            PiShareIngest.STAGE,
            shareIngestFor(loaded(live = true, phase = PiSessionPhase.CONNECTED)),
        )
    }

    @Test
    fun `a session known to be ended refuses the share`() {
        assertEquals(
            PiShareIngest.REFUSE_ENDED,
            shareIngestFor(loaded(live = false, phase = PiSessionPhase.CONNECTED)),
        )
    }

    @Test
    fun `a live session that is not current holds the share`() {
        assertEquals(
            PiShareIngest.HOLD,
            shareIngestFor(loaded(live = true, phase = PiSessionPhase.RECONNECTING)),
        )
        assertEquals(
            PiShareIngest.HOLD,
            shareIngestFor(loaded(live = true, phase = PiSessionPhase.CATCHING_UP)),
        )
    }

    @Test
    fun `a session without a summary holds the share`() {
        assertEquals(
            PiShareIngest.HOLD,
            shareIngestFor(
                PiSessionUiState.Loaded(null, PiTranscript(emptyList(), false), PiSessionPhase.CACHED_CHECKING),
            ),
        )
    }

    @Test
    fun `loading and unknown hold the share`() {
        assertEquals(PiShareIngest.HOLD, shareIngestFor(PiSessionUiState.Loading))
        assertEquals(PiShareIngest.HOLD, shareIngestFor(PiSessionUiState.Unknown))
    }

    private fun loaded(live: Boolean, phase: PiSessionPhase) = PiSessionUiState.Loaded(
        summary(live),
        PiTranscript(emptyList(), false),
        phase,
    )

    private fun summary(live: Boolean) = PiSession(
        key = PiSessionKey("s1", "i1"),
        name = null,
        cwd = "/repo",
        model = null,
        thinkingLevel = null,
        firstSeen = 1,
        lastSeen = 2,
        endedAt = if (live) null else 2,
        endReason = null,
        live = live,
        state = if (live) PiState.IDLE else PiState.ENDED,
        contextPercent = null,
    )
}
