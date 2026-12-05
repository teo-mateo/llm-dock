package com.hpz.llmdockchat.data

import com.hpz.llmdockchat.core.auth.SessionState
import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.AuthInterceptor
import com.hpz.llmdockchat.core.net.BaseUrl
import com.hpz.llmdockchat.core.net.BaseUrlResult
import com.hpz.llmdockchat.data.model.PiAttachmentUploadOutcome
import com.hpz.llmdockchat.data.model.Rejection
import com.hpz.llmdockchat.testing.FakeServerUrlStore
import com.hpz.llmdockchat.testing.FakeTokenStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class PiAttachmentsRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: PiAttachmentsRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val urlStore = FakeServerUrlStore(
            (BaseUrl.normalize(server.url("/").toString()) as BaseUrlResult.Valid).baseUrl,
        )
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(FakeTokenStore("totp-test"), SessionState()))
            .build()
        repository = PiAttachmentsRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `200 with an id is Uploaded`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .body("""{"id":"abc123","mime_type":"image/jpeg","size_bytes":4096}""")
                .build(),
        )

        val outcome = repository.upload("s1", "data:image/jpeg;base64,AAAA")

        assertEquals(PiAttachmentUploadOutcome.Uploaded("abc123"), outcome)
    }

    @Test
    fun `posts the data url to the session attachments path`() = runTest {
        server.enqueue(
            MockResponse.Builder()
                .body("""{"id":"abc123","mime_type":"image/jpeg","size_bytes":4096}""")
                .build(),
        )

        repository.upload("s1", "data:image/jpeg;base64,AAAA")

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/pi/sessions/s1/attachments", request.url.encodedPath)
        assertEquals("""{"data_url":"data:image/jpeg;base64,AAAA"}""", request.body?.utf8())
    }

    @Test
    fun `400 invalid_body is Rejected INVALID_BODY`() = runTest {
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"invalid_body"}""").build())

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.INVALID_BODY),
            repository.upload("s1", "not-a-data-url"),
        )
    }

    @Test
    fun `400 invalid_attachment is Rejected INVALID_ATTACHMENT`() = runTest {
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"invalid_attachment"}""").build())

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.INVALID_ATTACHMENT),
            repository.upload("s1", "data:image/jpeg;base64,AAAA"),
        )
    }

    @Test
    fun `400 attachment_too_large is Rejected ATTACHMENT_TOO_LARGE`() = runTest {
        server.enqueue(
            MockResponse.Builder().code(400).body("""{"error":"attachment_too_large"}""").build(),
        )

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.ATTACHMENT_TOO_LARGE),
            repository.upload("s1", "data:image/jpeg;base64,AAAA"),
        )
    }

    @Test
    fun `404 unknown_session is Rejected UNKNOWN_SESSION`() = runTest {
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":"unknown_session"}""").build())

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.UNKNOWN_SESSION),
            repository.upload("s1", "data:image/jpeg;base64,AAAA"),
        )
    }

    @Test
    fun `429 rate_limited is Rejected RATE_LIMITED`() = runTest {
        server.enqueue(MockResponse.Builder().code(429).body("""{"error":"rate_limited"}""").build())

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.RATE_LIMITED),
            repository.upload("s1", "data:image/jpeg;base64,AAAA"),
        )
    }

    @Test
    fun `unknown 400 is Rejected OTHER and carries no wire text`() = runTest {
        server.enqueue(MockResponse.Builder().code(400).body("""{"error":"something_else"}""").build())

        assertEquals(
            PiAttachmentUploadOutcome.Rejected(Rejection.OTHER),
            repository.upload("s1", "data:image/jpeg;base64,AAAA"),
        )
    }
}
