package com.hpz.llmdockchat.data.dto

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PiCommandResponseDto(
    @SerialName("command_id") val commandId: String? = null,
    val ok: Boolean? = null,
    val error: String? = null,
    val pending: Boolean? = null,
)

// The empty list must never reach the wire: a text-only send is `{"text": ...}`
// byte for byte, and the server reads a non-empty list as the image-bearing kind.
@Serializable
data class PiMessageRequestDto(
    val text: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val attachments: List<String> = emptyList(),
)

@Serializable
data class PiAttachmentUploadRequestDto(
    @SerialName("data_url") val dataUrl: String,
)

@Serializable
data class PiAttachmentUploadResponseDto(
    val id: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("size_bytes") val sizeBytes: Int,
)
