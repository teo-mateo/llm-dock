package com.hpz.llmdockchat.testing

import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.BaseUrl
import com.hpz.llmdockchat.data.PiAttachmentsRepository
import com.hpz.llmdockchat.data.model.PiAttachmentUploadOutcome
import com.hpz.llmdockchat.data.model.Rejection
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient

class FakePiAttachmentsRepository : PiAttachmentsRepository(
    ApiClient(
        OkHttpClient.Builder().build(),
        FakeServerUrlStore(BaseUrl.restore("http://localhost")!!),
        ApiJson,
        Dispatchers.IO,
    ),
) {
    var nextOutcome: PiAttachmentUploadOutcome = PiAttachmentUploadOutcome.Uploaded("srv-1")
    var uploadedDataUrls: List<String> = emptyList()
    var uploadCount = 0

    override suspend fun upload(
        sessionId: String,
        dataUrl: String,
        server: BaseUrl?,
    ): PiAttachmentUploadOutcome {
        uploadCount += 1
        uploadedDataUrls = uploadedDataUrls + dataUrl
        return if (nextOutcome is PiAttachmentUploadOutcome.Uploaded) {
            PiAttachmentUploadOutcome.Uploaded("srv-$uploadCount")
        } else {
            nextOutcome
        }
    }

    fun failWith(reason: Rejection) {
        nextOutcome = PiAttachmentUploadOutcome.Rejected(reason)
    }
}
