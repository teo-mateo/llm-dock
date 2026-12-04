package com.hpz.llmdockchat.data

import com.hpz.llmdockchat.core.error.AppError
import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiException
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.BaseUrl
import com.hpz.llmdockchat.core.net.Endpoints
import com.hpz.llmdockchat.data.dto.PiAttachmentUploadRequestDto
import com.hpz.llmdockchat.data.dto.PiAttachmentUploadResponseDto
import com.hpz.llmdockchat.data.model.PiAttachmentUploadOutcome
import com.hpz.llmdockchat.data.model.Rejection
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString

const val MAX_PI_ATTACHMENTS = 8
const val MAX_PI_ATTACHMENT_BYTES = 4 * 1024 * 1024

open class PiAttachmentsRepository(private val api: ApiClient) {

    open suspend fun upload(
        sessionId: String,
        dataUrl: String,
        server: BaseUrl? = null,
    ): PiAttachmentUploadOutcome = try {
        val response = api.request(
            method = "POST",
            server = server,
            path = Endpoints.piSessionAttachments(sessionId),
            deserializer = PiAttachmentUploadResponseDto.serializer(),
            body = ApiJson.encodeToString(PiAttachmentUploadRequestDto(dataUrl)),
        )
        PiAttachmentUploadOutcome.Uploaded(response.id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ApiException) {
        PiAttachmentUploadOutcome.Rejected(rejectionOf(e))
    }
}

private fun rejectionOf(e: ApiException): Rejection {
    val error = e.error
    if (error is AppError.Http) {
        return when (error.status) {
            404 -> Rejection.UNKNOWN_SESSION
            429 -> Rejection.RATE_LIMITED
            400 -> when (error.message) {
                "invalid_body" -> Rejection.INVALID_BODY
                "invalid_attachment" -> Rejection.INVALID_ATTACHMENT
                "attachment_too_large" -> Rejection.ATTACHMENT_TOO_LARGE
                else -> Rejection.OTHER
            }
            else -> Rejection.OTHER
        }
    }
    return Rejection.OTHER
}
