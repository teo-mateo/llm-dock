package com.hpz.llmdockchat.feature.pi

enum class PiShareIngest { STAGE, REFUSE_ENDED, HOLD }

fun shareIngestFor(state: PiSessionUiState): PiShareIngest = when (state) {
    is PiSessionUiState.Loaded -> when {
        state.commandsAvailable -> PiShareIngest.STAGE
        state.summary?.live == false -> PiShareIngest.REFUSE_ENDED
        else -> PiShareIngest.HOLD
    }
    PiSessionUiState.Loading,
    PiSessionUiState.Unknown,
    -> PiShareIngest.HOLD
}
