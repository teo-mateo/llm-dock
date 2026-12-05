package com.hpz.llmdockchat.feature.pi

enum class PiAttachmentState { UPLOADING, READY, FAILED }

data class PiStagedImage(
    val id: Long,
    val dataUrl: String,
    val state: PiAttachmentState,
    val serverId: String? = null,
)
