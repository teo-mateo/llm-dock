package com.hpz.llmdockchat.feature.pi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hpz.llmdockchat.core.attachment.AttachmentImporter
import com.hpz.llmdockchat.core.attachment.dataUrlDecodedBytes
import com.hpz.llmdockchat.data.MAX_PI_ATTACHMENT_BYTES
import com.hpz.llmdockchat.data.MAX_PI_ATTACHMENTS
import com.hpz.llmdockchat.data.PiAttachmentsRepository
import com.hpz.llmdockchat.data.PiCommandsRepository
import com.hpz.llmdockchat.data.model.PiAttachmentUploadOutcome
import com.hpz.llmdockchat.data.model.PiCommandOutcome
import com.hpz.llmdockchat.data.model.PiSessionKey
import com.hpz.llmdockchat.data.model.Rejection
import com.hpz.llmdockchat.feature.share.StagedShare
import com.hpz.llmdockchat.feature.share.mergedDraft
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PiComposerState(
    val draft: String = "",
    val sending: Boolean = false,
    val stopping: Boolean = false,
    val notice: String? = null,
    val lastStopAt: Long? = null,
    val stagedImages: List<PiStagedImage> = emptyList(),
) {
    val canSend: Boolean
        get() = (draft.isNotBlank() || stagedImages.any { it.state == PiAttachmentState.READY }) &&
            stagedImages.none { it.state == PiAttachmentState.UPLOADING } &&
            !sending
}

internal class PiSessionViewModel(
    private val key: PiSessionKey,
    private val runtime: PiSessionRuntime,
    private val commandsRepository: PiCommandsRepository,
    private val attachmentsRepository: PiAttachmentsRepository,
    private val attachmentImporter: AttachmentImporter,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    val state = runtime.state
    private val _composerState = MutableStateFlow(PiComposerState())
    val composerState: StateFlow<PiComposerState> = _composerState.asStateFlow()
    private var stagedCounter = 0L

    fun start() = runtime.start(viewModelScope)
    fun flush() = runtime.flush()

    override fun onCleared() {
        runtime.stop()
        super.onCleared()
    }

    fun onDraftChange(value: String) {
        _composerState.value = _composerState.value.copy(draft = value)
    }

    fun onImportAttachment(uri: String, failureMessage: String) {
        if (_composerState.value.stagedImages.size >= MAX_PI_ATTACHMENTS) {
            refuseOverCap()
            return
        }
        viewModelScope.launch {
            val dataUrl = attachmentImporter.import(uri)
            if (dataUrl == null) {
                onAttachmentFailed(failureMessage)
                return@launch
            }
            val decoded = dataUrlDecodedBytes(dataUrl)
            if (decoded != null && decoded > MAX_PI_ATTACHMENT_BYTES) {
                _composerState.value = _composerState.value.copy(
                    notice = rejectionMessage(Rejection.ATTACHMENT_TOO_LARGE),
                )
                return@launch
            }
            stageAndUpload(dataUrl)
        }
    }

    fun onAttachmentFailed(message: String) {
        _composerState.value = _composerState.value.copy(notice = message)
    }

    fun ingestSharedDraft(share: StagedShare) {
        if (share.text.isNotBlank()) {
            val current = _composerState.value
            _composerState.value = current.copy(draft = mergedDraft(current.draft, share.text))
        }
        for (dataUrl in share.attachments) {
            if (_composerState.value.stagedImages.size >= MAX_PI_ATTACHMENTS) {
                refuseOverCap()
                break
            }
            val decoded = dataUrlDecodedBytes(dataUrl)
            if (decoded != null && decoded > MAX_PI_ATTACHMENT_BYTES) {
                _composerState.value = _composerState.value.copy(
                    notice = rejectionMessage(Rejection.ATTACHMENT_TOO_LARGE),
                )
                continue
            }
            stageAndUpload(dataUrl)
        }
    }

    fun onRemoveAttachment(id: Long) {
        val current = _composerState.value
        _composerState.value = current.copy(
            stagedImages = current.stagedImages.filterNot { it.id == id },
        )
    }

    fun onShareRefused() {
        _composerState.value = _composerState.value.copy(notice = SHARE_SESSION_ENDED)
    }

    fun send() {
        val server = runtime.commandServer() ?: return
        val current = _composerState.value
        if (!current.canSend) return
        val sent = current.stagedImages
            .filter { it.state == PiAttachmentState.READY && it.serverId != null }
        val attachmentIds = sent.mapNotNull { it.serverId }
        val sentIds = sent.map { it.id }.toSet()
        _composerState.value = current.copy(sending = true)
        viewModelScope.launch {
            try {
                val outcome = commandsRepository.send(key, current.draft, attachmentIds, server)
                if (runtime.commandServer() != server) return@launch
                val settled = outcome == PiCommandOutcome.Done || outcome == PiCommandOutcome.Pending
                _composerState.value = _composerState.value.copy(
                    draft = if (settled) "" else _composerState.value.draft,
                    stagedImages = if (settled) {
                        _composerState.value.stagedImages.filterNot { it.id in sentIds }
                    } else {
                        _composerState.value.stagedImages
                    },
                    notice = if (settled) null else outcomeMessage(outcome),
                )
            } finally {
                _composerState.value = _composerState.value.copy(sending = false)
            }
        }
    }

    fun stop() {
        val server = runtime.commandServer() ?: return
        val current = _composerState.value
        if (current.stopping) return
        _composerState.value = current.copy(stopping = true, lastStopAt = clock())
        viewModelScope.launch {
            try {
                commandsRepository.abort(key, server)
            } finally {
                _composerState.value = _composerState.value.copy(stopping = false)
            }
        }
    }

    private fun refuseOverCap() {
        _composerState.value = _composerState.value.copy(
            notice = rejectionMessage(Rejection.INVALID_ATTACHMENTS),
        )
    }

    private fun stageAndUpload(dataUrl: String) {
        val current = _composerState.value
        if (current.stagedImages.size >= MAX_PI_ATTACHMENTS) {
            refuseOverCap()
            return
        }
        stagedCounter += 1
        val id = stagedCounter
        _composerState.value = current.copy(
            stagedImages = current.stagedImages + PiStagedImage(id, dataUrl, PiAttachmentState.UPLOADING),
        )
        viewModelScope.launch { uploadStaged(id, dataUrl) }
    }

    private suspend fun uploadStaged(id: Long, dataUrl: String) {
        when (val outcome = attachmentsRepository.upload(key.sessionId, dataUrl, runtime.commandServer())) {
            is PiAttachmentUploadOutcome.Uploaded -> updateStaged(id) {
                it.copy(state = PiAttachmentState.READY, serverId = outcome.id)
            }
            is PiAttachmentUploadOutcome.Rejected -> {
                updateStaged(id) { it.copy(state = PiAttachmentState.FAILED) }
                _composerState.value = _composerState.value.copy(
                    notice = outcomeMessage(PiCommandOutcome.Rejected(outcome.reason)),
                )
            }
        }
    }

    private fun updateStaged(id: Long, transform: (PiStagedImage) -> PiStagedImage) {
        val current = _composerState.value
        _composerState.value = current.copy(
            stagedImages = current.stagedImages.map { if (it.id == id) transform(it) else it },
        )
    }
}
