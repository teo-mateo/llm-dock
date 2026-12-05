package com.hpz.llmdockchat.feature.pi

import androidx.lifecycle.viewModelScope
import com.hpz.llmdockchat.core.attachment.AttachmentImporter
import com.hpz.llmdockchat.core.attachment.AttachmentReader
import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.BaseUrl
import com.hpz.llmdockchat.core.net.SseTransport
import com.hpz.llmdockchat.data.MAX_PI_ATTACHMENTS
import com.hpz.llmdockchat.data.PiAttachmentsRepository
import com.hpz.llmdockchat.data.PiCommandsRepository
import com.hpz.llmdockchat.data.model.PiAttachmentUploadOutcome
import com.hpz.llmdockchat.data.model.PiCommandOutcome
import com.hpz.llmdockchat.data.model.PiSessionKey
import com.hpz.llmdockchat.data.model.Rejection
import com.hpz.llmdockchat.feature.share.StagedShare
import com.hpz.llmdockchat.testing.CannedPiReader
import com.hpz.llmdockchat.testing.FakePiAttachmentsRepository
import com.hpz.llmdockchat.testing.FakePiCommandsRepository
import com.hpz.llmdockchat.testing.FakeServerUrlStore
import com.hpz.llmdockchat.testing.FakeSseTransport
import com.hpz.llmdockchat.testing.MainDispatcherRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okhttp3.OkHttpClient

private val OVERSIZED_DATA_URL = "data:image/jpeg;base64," + "A".repeat(5_600_000)

private class GatedPiAttachmentsRepository : PiAttachmentsRepository(
    ApiClient(
        OkHttpClient.Builder().build(),
        FakeServerUrlStore(BaseUrl.restore("http://localhost")!!),
        ApiJson,
        Dispatchers.IO,
    ),
) {
    val gate = CompletableDeferred<Unit>()
    var uploadCount = 0

    override suspend fun upload(
        sessionId: String,
        dataUrl: String,
        server: BaseUrl?,
    ): PiAttachmentUploadOutcome {
        uploadCount += 1
        gate.await()
        return PiAttachmentUploadOutcome.Uploaded("srv-$uploadCount")
    }
}

private class GatedPiCommandsRepository : PiCommandsRepository(
    ApiClient(
        OkHttpClient.Builder().build(),
        FakeServerUrlStore(BaseUrl.restore("http://localhost")!!),
        ApiJson,
        Dispatchers.IO,
    ),
) {
    val gate = CompletableDeferred<Unit>()
    var sentText: String? = null
    var sentAttachmentIds: List<String>? = null

    override suspend fun send(
        key: PiSessionKey,
        text: String,
        attachmentIds: List<String>,
        server: BaseUrl?,
    ): PiCommandOutcome {
        sentText = text
        sentAttachmentIds = attachmentIds
        gate.await()
        return PiCommandOutcome.Done
    }

    override suspend fun abort(key: PiSessionKey, server: BaseUrl?): PiCommandOutcome =
        PiCommandOutcome.Done
}

class PiSessionAttachmentsTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    @get:Rule val temporary = TemporaryFolder()
    private val cacheScopes = mutableListOf<CoroutineScope>()
    private val viewModels = mutableListOf<PiSessionViewModel>()

    private val key = PiSessionKey("s1", "i1")

    @After
    fun tearDown() {
        viewModels.forEach { it.viewModelScope.cancel() }
        viewModels.clear()
        cacheScopes.forEach { it.cancel() }
    }

    private fun viewModel(
        commands: PiCommandsRepository = FakePiCommandsRepository(),
        attachments: PiAttachmentsRepository = FakePiAttachmentsRepository(),
        reader: AttachmentReader = CannedPiReader(),
    ): PiSessionViewModel = PiSessionViewModel(
        key,
        PiRuntimeFixture(
            temporary.newFolder(),
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined).also { cacheScopes += it },
        ).runtime(connectedTransport()),
        commands,
        attachments,
        AttachmentImporter(reader, Dispatchers.Unconfined),
    ).also { viewModels += it }

    private fun connectedTransport(): SseTransport =
        FakeSseTransport().apply { payloads = listOf(piSummary()); stayOpen = true }

    @Test
    fun `a pick stages a chip that uploads to ready`() = runTest {
        val attachments = FakePiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments)
        viewModel.start()

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")

        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals(PiAttachmentState.READY, staged[0].state)
        assertEquals("srv-1", staged[0].serverId)
        assertEquals(CannedPiReader.SMALL_DATA_URL, staged[0].dataUrl)
        assertEquals(listOf(CannedPiReader.SMALL_DATA_URL), attachments.uploadedDataUrls)
    }

    @Test
    fun `the chip shows uploading until the upload returns`() = runTest {
        val attachments = GatedPiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments)
        viewModel.start()
        viewModel.onDraftChange("look at this")

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")

        assertEquals(PiAttachmentState.UPLOADING, viewModel.composerState.value.stagedImages[0].state)
        assertFalse(viewModel.composerState.value.canSend)

        attachments.gate.complete(Unit)
        runCurrent()

        assertEquals(PiAttachmentState.READY, viewModel.composerState.value.stagedImages[0].state)
        assertTrue(viewModel.composerState.value.canSend)
    }

    @Test
    fun `send is blocked while an upload is pending, then carries the id`() = runTest {
        val commands = FakePiCommandsRepository()
        val attachments = GatedPiAttachmentsRepository()
        val viewModel = viewModel(commands = commands, attachments = attachments)
        viewModel.start()
        viewModel.onDraftChange("look at this")

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        viewModel.send()
        assertNull(commands.sentText)

        attachments.gate.complete(Unit)
        runCurrent()
        viewModel.send()

        assertEquals("look at this", commands.sentText)
        assertEquals(listOf("srv-1"), commands.sentAttachmentIds)
    }

    @Test
    fun `image-only send posts blank text with the ready ids`() = runTest {
        val commands = FakePiCommandsRepository()
        val viewModel = viewModel(commands = commands)
        viewModel.start()

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        viewModel.onImportAttachment("content://pick/2", "That image could not be read.")
        viewModel.send()

        assertEquals("", commands.sentText)
        assertEquals(listOf("srv-1", "srv-2"), commands.sentAttachmentIds)
        assertTrue(viewModel.composerState.value.stagedImages.isEmpty())
        assertEquals("", viewModel.composerState.value.draft)
        assertNull(viewModel.composerState.value.notice)
    }

    @Test
    fun `a send with text and images clears both on done`() = runTest {
        val commands = FakePiCommandsRepository()
        val viewModel = viewModel(commands = commands)
        viewModel.start()
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        viewModel.onDraftChange("look at this")

        viewModel.send()

        assertEquals("look at this", commands.sentText)
        assertEquals(listOf("srv-1"), commands.sentAttachmentIds)
        assertTrue(viewModel.composerState.value.stagedImages.isEmpty())
        assertEquals("", viewModel.composerState.value.draft)
    }

    @Test
    fun `a rejection keeps the chips and the draft`() = runTest {
        val commands = FakePiCommandsRepository()
        commands.sendOutcome = PiCommandOutcome.Rejected(Rejection.OFFLINE)
        val viewModel = viewModel(commands = commands)
        viewModel.start()
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        viewModel.onDraftChange("look at this")

        viewModel.send()

        assertEquals("look at this", viewModel.composerState.value.draft)
        assertEquals(1, viewModel.composerState.value.stagedImages.size)
        assertEquals("pi is offline", viewModel.composerState.value.notice)
        assertEquals("srv-1", commands.sentAttachmentIds?.single())
    }

    @Test
    fun `a pick over the cap is refused with a notice`() = runTest {
        val viewModel = viewModel()
        viewModel.start()

        repeat(MAX_PI_ATTACHMENTS) {
            viewModel.onImportAttachment("content://pick/$it", "That image could not be read.")
        }
        viewModel.onImportAttachment("content://pick/over", "That image could not be read.")

        assertEquals(MAX_PI_ATTACHMENTS, viewModel.composerState.value.stagedImages.size)
        assertEquals("Up to 8 images per message", viewModel.composerState.value.notice)
    }

    @Test
    fun `an oversized pick is refused before upload`() = runTest {
        val attachments = FakePiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments, reader = CannedPiReader(OVERSIZED_DATA_URL))
        viewModel.start()

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")

        assertTrue(viewModel.composerState.value.stagedImages.isEmpty())
        assertEquals(0, attachments.uploadCount)
        assertEquals("Image is too large (max 4 MB)", viewModel.composerState.value.notice)
    }

    @Test
    fun `an unreadable pick reports the caller's message`() = runTest {
        val attachments = FakePiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments, reader = CannedPiReader(null))
        viewModel.start()

        viewModel.onImportAttachment("content://pick/1", "That photo could not be read.")

        assertTrue(viewModel.composerState.value.stagedImages.isEmpty())
        assertEquals(0, attachments.uploadCount)
        assertEquals("That photo could not be read.", viewModel.composerState.value.notice)
    }

    @Test
    fun `a failed upload marks the chip failed and sets the notice`() = runTest {
        val attachments = FakePiAttachmentsRepository()
        attachments.failWith(Rejection.ATTACHMENT_TOO_LARGE)
        val viewModel = viewModel(attachments = attachments)
        viewModel.start()

        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")

        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals(PiAttachmentState.FAILED, staged[0].state)
        assertNull(staged[0].serverId)
        assertEquals("Image is too large (max 4 MB)", viewModel.composerState.value.notice)
        assertFalse(viewModel.composerState.value.canSend)
    }

    @Test
    fun `removing a chip drops it by id`() = runTest {
        val viewModel = viewModel()
        viewModel.start()
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        viewModel.onImportAttachment("content://pick/2", "That image could not be read.")
        val ids = viewModel.composerState.value.stagedImages.map { it.id }

        viewModel.onRemoveAttachment(ids.last())

        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals("srv-1", staged[0].serverId)
    }

    @Test
    fun `a shared draft stages its images and merges its text`() = runTest {
        val attachments = FakePiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments)
        viewModel.start()

        viewModel.ingestSharedDraft(
            StagedShare(text = "look at this", attachments = listOf(CannedPiReader.SMALL_DATA_URL)),
        )

        assertEquals("look at this", viewModel.composerState.value.draft)
        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals(PiAttachmentState.READY, staged[0].state)
        assertEquals(listOf(CannedPiReader.SMALL_DATA_URL), attachments.uploadedDataUrls)
    }

    @Test
    fun `a shared draft with blank text keeps the draft`() = runTest {
        val viewModel = viewModel()
        viewModel.start()
        viewModel.onDraftChange("my own words")

        viewModel.ingestSharedDraft(StagedShare(attachments = listOf(CannedPiReader.SMALL_DATA_URL)))

        assertEquals("my own words", viewModel.composerState.value.draft)
        assertEquals(1, viewModel.composerState.value.stagedImages.size)
    }

    @Test
    fun `a shared draft over the cap refuses the rest`() = runTest {
        val viewModel = viewModel()
        viewModel.start()
        repeat(MAX_PI_ATTACHMENTS - 1) {
            viewModel.onImportAttachment("content://pick/$it", "That image could not be read.")
        }

        viewModel.ingestSharedDraft(
            StagedShare(
                attachments = listOf(CannedPiReader.SMALL_DATA_URL, CannedPiReader.SMALL_DATA_URL),
            ),
        )

        assertEquals(MAX_PI_ATTACHMENTS, viewModel.composerState.value.stagedImages.size)
        assertEquals("Up to 8 images per message", viewModel.composerState.value.notice)
    }

    @Test
    fun `an oversized shared image is refused but the rest stage`() = runTest {
        val viewModel = viewModel()
        viewModel.start()

        viewModel.ingestSharedDraft(
            StagedShare(attachments = listOf(OVERSIZED_DATA_URL, CannedPiReader.SMALL_DATA_URL)),
        )

        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals(CannedPiReader.SMALL_DATA_URL, staged[0].dataUrl)
        assertEquals("Image is too large (max 4 MB)", viewModel.composerState.value.notice)
    }

    @Test
    fun `canSend needs text or a ready image and no pending upload`() = runTest {
        val attachments = GatedPiAttachmentsRepository()
        val viewModel = viewModel(attachments = attachments)
        viewModel.start()
        assertFalse(viewModel.composerState.value.canSend)

        viewModel.onDraftChange("hello")
        assertTrue(viewModel.composerState.value.canSend)

        viewModel.onDraftChange("   ")
        assertFalse(viewModel.composerState.value.canSend)

        viewModel.onDraftChange("")
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        assertFalse(viewModel.composerState.value.canSend)

        attachments.gate.complete(Unit)
        runCurrent()
        assertTrue(viewModel.composerState.value.canSend)
    }

    @Test
    fun `an image staged while a send is in flight survives the settle`() = runTest {
        val commands = GatedPiCommandsRepository()
        val viewModel = viewModel(commands = commands)
        viewModel.start()
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")

        viewModel.send()
        viewModel.onImportAttachment("content://pick/2", "That image could not be read.")
        commands.gate.complete(Unit)
        runCurrent()

        assertEquals(listOf("srv-1"), commands.sentAttachmentIds)
        assertEquals(
            listOf("srv-2"),
            viewModel.composerState.value.stagedImages.mapNotNull { it.serverId },
        )
    }

    @Test
    fun `a failed chip stays visible after a settled send`() = runTest {
        val commands = FakePiCommandsRepository()
        val attachments = FakePiAttachmentsRepository()
        val viewModel = viewModel(commands = commands, attachments = attachments)
        viewModel.start()
        viewModel.onImportAttachment("content://pick/1", "That image could not be read.")
        attachments.failWith(Rejection.ATTACHMENT_TOO_LARGE)
        viewModel.onImportAttachment("content://pick/2", "That image could not be read.")

        viewModel.send()

        assertEquals(listOf("srv-1"), commands.sentAttachmentIds)
        val staged = viewModel.composerState.value.stagedImages
        assertEquals(1, staged.size)
        assertEquals(PiAttachmentState.FAILED, staged[0].state)
    }

    @Test
    fun `a share refused for an ended session names why`() = runTest {
        val viewModel = viewModel()
        viewModel.start()

        viewModel.onShareRefused()

        assertEquals("Session ended — image not attached", viewModel.composerState.value.notice)
    }
}
