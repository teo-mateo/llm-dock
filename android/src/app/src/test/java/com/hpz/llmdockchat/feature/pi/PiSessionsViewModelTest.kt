package com.hpz.llmdockchat.feature.pi

import com.hpz.llmdockchat.core.error.AppError
import com.hpz.llmdockchat.core.net.ApiException
import com.hpz.llmdockchat.data.PiSessionsRepository
import com.hpz.llmdockchat.testing.FakePiSessionDeleteRepository
import com.hpz.llmdockchat.testing.FakeSseTransport
import com.hpz.llmdockchat.testing.MainDispatcherRule
import com.hpz.llmdockchat.testing.ScriptedSseTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PiSessionsViewModelTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    private fun sessionFields(
        id: String,
        name: String,
        cwd: String,
        live: Boolean,
        lastSeen: Long,
        contextPercent: Double?,
        parent: String? = null,
        parentInstance: String? = null,
        project: String? = null,
    ): String = """
        "session_id":"$id","instance_id":"i1","name":"$name","cwd":"$cwd",
        "model":null,"thinking_level":null,"first_seen":0,"last_seen":$lastSeen,
        "ended_at":null,"end_reason":null,"live":$live,"state":"idle",
        "context_percent":$contextPercent
        ${parent?.let { ",\"parent_session_id\":\"$it\"" } ?: ""}
        ${parentInstance?.let { ",\"parent_instance_id\":\"$it\"" } ?: ""}
        ${project?.let { ",\"project\":\"$it\"" } ?: ""}
    """.trimIndent()

    private fun snapshotJson(): String = """
        {"type":"snapshot","sessions":[
            {${sessionFields("live", "live-one", "/repo/live", true, 2000, 22.5)}},
            {${sessionFields("ended", "ended-one", "/repo/ended", false, 1000, null)}}
        ]}
    """.trimIndent()

    private fun liveRoots(tree: PiSessionTree): List<String> =
        tree.live.flatMap { group -> group.roots.map { it.session.key.sessionId } }

    private fun endedRoots(tree: PiSessionTree): List<String> =
        tree.ended.flatMap { group -> group.roots.map { it.session.key.sessionId } }

    private fun settle(viewModel: PiSessionsViewModel): PiSessionsUiState.Loaded = runBlocking {
        withTimeout(5_000) {
            viewModel.state.first { it is PiSessionsUiState.Loaded }
        }
    } as PiSessionsUiState.Loaded

    private fun viewModel(
        repository: PiSessionsRepository,
        deletes: FakePiSessionDeleteRepository = FakePiSessionDeleteRepository(),
        undoWindowMs: Long = 0L,
    ) = PiSessionsViewModel(repository, deletes, undoWindowMs)

    /**
     * What the Pi tab's `LaunchedEffect` does — collect the session stream and
     * feed it back into the ViewModel. Production owns this at the composition
     * boundary (see [PiSessionsViewModel.observeSessionsStream] for why); a
     * plain unit test has no composition, so it wires the same line by hand.
     */
    @OptIn(DelicateCoroutinesApi::class)
    private fun PiSessionsViewModel.startStreamsLikeTheScreenWould() {
        GlobalScope.launch(Dispatchers.Main) { observeSessionsStream().collect { applySessionsUpdate(it) } }
    }

    @Test
    fun `starts loading`() {
        val viewModel = viewModel(PiSessionsRepository(FakeSseTransport()))
        assertTrue(viewModel.state.value is PiSessionsUiState.Loading)
    }

    @Test
    fun `loaded splits live and ended`() {
        val transport = FakeSseTransport()
        transport.payloads = listOf(snapshotJson())
        val viewModel = viewModel(PiSessionsRepository(transport))
        viewModel.startStreamsLikeTheScreenWould()

        val loaded = settle(viewModel)
        assertEquals(listOf("live"), loaded.live.map { it.key.sessionId })
        assertEquals(listOf("ended"), loaded.ended.map { it.key.sessionId })
        assertFalse(loaded.stale)
    }

    @Test
    fun `needs answer reaches the loaded state through the stream`() {
        val transport = FakeSseTransport()
        transport.payloads = listOf(
            snapshotJson(),
            """
                {"type":"session","session_id":"live","instance_id":"i1","name":"live-one",
                 "cwd":"/repo/live","model":null,"thinking_level":null,"first_seen":0,
                 "last_seen":2000,"ended_at":null,"end_reason":null,"live":true,
                 "state":"working","context_percent":null,
                 "prompts":[{"prompt_id":"p1","kind":"approval","title":"Approve rm?"}]}
            """.trimIndent(),
        )
        val viewModel = viewModel(PiSessionsRepository(transport))
        viewModel.startStreamsLikeTheScreenWould()

        val loaded = runBlocking {
            withTimeout(5_000) {
                viewModel.state.first { state ->
                    state is PiSessionsUiState.Loaded && state.live.single().needsAnswer
                }
            }
        } as PiSessionsUiState.Loaded
        assertEquals(listOf("live"), loaded.live.map { it.key.sessionId })
    }

    @Test
    fun `stale is passed through`() {
        val transport = ScriptedSseTransport()
        transport.script(ScriptedSseTransport.Leg(failWith = RuntimeException("down")))
        transport.whenScriptRunsOut = { ScriptedSseTransport.Leg(park = true) }
        val viewModel = viewModel(PiSessionsRepository(transport))
        viewModel.startStreamsLikeTheScreenWould()

        val loaded = settle(viewModel)
        assertTrue(loaded.stale)
        assertTrue(loaded.live.isEmpty())
        assertTrue(loaded.ended.isEmpty())
    }

    @Test
    fun `the ViewModel does not subscribe by itself`() = runBlocking {
        val transport = FakeSseTransport()
        transport.payloads = listOf(snapshotJson())
        viewModel(PiSessionsRepository(transport))

        delay(300)
        assertEquals("nothing subscribed, so nothing should have connected", 0, transport.requests.size)
    }

    @Test
    fun `cancelling the screen's collector closes the socket and nothing resubscribes`() = runBlocking {
        val transport = FakeSseTransport().apply { stayOpen = true }
        transport.payloads = listOf(snapshotJson())
        val viewModel = viewModel(PiSessionsRepository(transport))

        val job = launch { viewModel.observeSessionsStream().collect { viewModel.applySessionsUpdate(it) } }
        withTimeout(5_000) { transport.parked.await() }

        // What leaving the PI tab does to the composition — deliberately NOT
        // clearing the ViewModel: the tab-switch idiom caches it across the
        // switch, exactly as it does on device.
        job.cancel()
        withTimeout(5_000) { transport.cancelled.await() }

        delay(300)
        assertEquals("the stream resubscribed after the screen went away", 1, transport.requests.size)
    }

    @Test
    fun `re-collecting shows the cached rows instead of a Loading flash`() = runBlocking {
        val transport = FakeSseTransport().apply { stayOpen = true }
        transport.payloads = listOf(snapshotJson())
        val viewModel = viewModel(PiSessionsRepository(transport))

        val first = launch { viewModel.observeSessionsStream().collect { viewModel.applySessionsUpdate(it) } }
        withTimeout(5_000) { viewModel.state.first { it is PiSessionsUiState.Loaded } }

        // Leaving the tab: the collector's scope goes away, the ViewModel stays.
        first.cancel()
        withTimeout(5_000) { transport.cancelled.await() }

        // Coming back: before the new stream says anything, the cached rows
        // must still be on screen — a Loading flash here is the regression.
        val cached = viewModel.state.value as PiSessionsUiState.Loaded
        assertEquals(listOf("live"), cached.live.map { it.key.sessionId })

        // The re-collected stream is live, not a zombie: a fresh snapshot lands.
        transport.payloads = listOf(
            """
                {"type":"snapshot","sessions":[
                    {${sessionFields("live", "live-one", "/repo/live", true, 2000, 22.5)}},
                    {${sessionFields("ended", "ended-one", "/repo/ended", false, 1000, null)}},
                    {${sessionFields("live2", "live-two", "/repo/live2", true, 3000, null)}}
                ]}
            """.trimIndent(),
        )
        val second = launch { viewModel.observeSessionsStream().collect { viewModel.applySessionsUpdate(it) } }
        val updated = withTimeout(5_000) {
            viewModel.state.first { state ->
                state is PiSessionsUiState.Loaded && state.live.any { it.key.sessionId == "live2" }
            }
        } as PiSessionsUiState.Loaded
        assertEquals(listOf("live", "live2"), updated.live.map { it.key.sessionId }.sorted())
        assertEquals(2, transport.requests.size)

        second.cancel()
    }

    private fun swipeAndSettle(
        undoWindowMs: Long,
    ): Triple<PiSessionsViewModel, PiSessionsUiState.Loaded, FakePiSessionDeleteRepository> {
        val transport = FakeSseTransport()
        transport.payloads = listOf(snapshotJson())
        val deletes = FakePiSessionDeleteRepository()
        val viewModel = viewModel(PiSessionsRepository(transport), deletes, undoWindowMs)
        viewModel.startStreamsLikeTheScreenWould()
        return Triple(viewModel, settle(viewModel), deletes)
    }

    @Test
    fun `a swipe hides the row before anything is sent`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 60_000L)

        viewModel.deleteWithUndo(loaded.ended.single())

        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertEquals(listOf("ended"), after.ended.map { it.key.sessionId })
        assertEquals(emptyList<String>(), endedRoots(after.tree))
        assertEquals(listOf("live"), liveRoots(after.tree))
        assertTrue(deletes.deleted.isEmpty())
    }

    @Test
    fun `the delete is sent when the undo window closes`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 0L)

        viewModel.deleteWithUndo(loaded.ended.single())

        assertEquals(listOf("ended"), deletes.deleted.map { it.sessionId })
        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertNull(after.pendingUndo)
    }

    @Test
    fun `undo inside the window sends nothing and brings the row back`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 60_000L)
        viewModel.deleteWithUndo(loaded.ended.single())

        viewModel.undoDelete()

        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertTrue(deletes.deleted.isEmpty())
        assertNull(after.pendingUndo)
        assertEquals(listOf("ended"), endedRoots(after.tree))
    }

    @Test
    fun `a second swipe commits the first`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 60_000L)

        viewModel.deleteWithUndo(loaded.ended.single())
        viewModel.deleteWithUndo(loaded.live.single())

        assertEquals(listOf("ended"), deletes.deleted.map { it.sessionId })
        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertEquals("live", after.pendingUndo?.key?.sessionId)
    }

    @Test
    fun `a failed delete brings the row back and names the failure`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 0L)
        deletes.failure = ApiException(AppError.Http(500, "The server failed to handle this request (HTTP 500).", false))

        viewModel.deleteWithUndo(loaded.ended.single())

        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertEquals(listOf("ended"), endedRoots(after.tree))
        assertEquals("The server failed to handle this request (HTTP 500).", after.actionError)
    }

    @Test
    fun `a running session refuses with its own message`() {
        val (viewModel, loaded, deletes) = swipeAndSettle(undoWindowMs = 0L)
        deletes.failure = ApiException(AppError.Http(409, "pi_session_live", true))

        viewModel.deleteWithUndo(loaded.live.single())

        val after = viewModel.state.value as PiSessionsUiState.Loaded
        assertEquals("A running session can't be deleted.", after.actionError)
        assertEquals(listOf("live"), liveRoots(after.tree))
    }

    @Test
    fun `a live subagent run nests under its ended parent`() {
        val transport = FakeSseTransport()
        transport.payloads = listOf(
            """
                {"type":"snapshot","sessions":[
                    {${sessionFields("root", "root", "/repo", false, 1000, null, project = "repo/one")}},
                    {${sessionFields("run", "run", "/repo", true, 2000, null, parent = "root", parentInstance = "i1", project = "repo/one")}}
                ]}
            """.trimIndent(),
        )
        val viewModel = viewModel(PiSessionsRepository(transport))
        viewModel.startStreamsLikeTheScreenWould()

        val loaded = settle(viewModel)
        assertTrue(loaded.tree.live.isEmpty())
        val group = loaded.tree.ended.single()
        assertEquals("repo/one", group.project)
        assertEquals("root", group.roots.single().session.key.sessionId)
        assertEquals(listOf("run"), group.roots.single().children.map { it.key.sessionId })
    }

    @Test
    fun `swiping a parent promotes its children until the undo window closes`() {
        val transport = FakeSseTransport()
        transport.payloads = listOf(
            """
                {"type":"snapshot","sessions":[
                    {${sessionFields("root", "root", "/repo", true, 1000, null, project = "repo/one")}},
                    {${sessionFields("run", "run", "/repo", true, 2000, null, parent = "root", parentInstance = "i1", project = "repo/one")}}
                ]}
            """.trimIndent(),
        )
        val viewModel = viewModel(PiSessionsRepository(transport), undoWindowMs = 60_000L)
        viewModel.startStreamsLikeTheScreenWould()
        val loaded = settle(viewModel)

        viewModel.deleteWithUndo(loaded.tree.live.single().roots.single().session)

        val after = viewModel.state.value as PiSessionsUiState.Loaded
        val roots = after.tree.live.single().roots
        assertEquals(listOf("run"), roots.map { it.session.key.sessionId })
        assertTrue(roots.single().children.isEmpty())
    }

    @Test
    fun `toggling a project flips only that section group`() {
        val viewModel = viewModel(PiSessionsRepository(FakeSseTransport()))

        viewModel.toggleProject(PiSection.LIVE, "a/b")

        assertFalse(piProjectExpanded(PiSection.LIVE, "a/b", viewModel.projectToggles.value))
        assertFalse(piProjectExpanded(PiSection.ENDED, "a/b", viewModel.projectToggles.value))

        viewModel.toggleProject(PiSection.LIVE, "a/b")

        assertTrue(piProjectExpanded(PiSection.LIVE, "a/b", viewModel.projectToggles.value))
    }
}
