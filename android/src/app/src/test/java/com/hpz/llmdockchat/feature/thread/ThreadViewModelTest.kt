package com.hpz.llmdockchat.feature.thread

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.hpz.llmdockchat.core.auth.Reauthenticator
import com.hpz.llmdockchat.core.auth.SessionState
import com.hpz.llmdockchat.core.error.AppError
import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiException
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.AuthInterceptor
import com.hpz.llmdockchat.core.net.SessionAuthenticator
import com.hpz.llmdockchat.data.ChatRepository
import com.hpz.llmdockchat.data.ConversationsRepository
import com.hpz.llmdockchat.data.McpServersRepository
import com.hpz.llmdockchat.data.PromptsRepository
import com.hpz.llmdockchat.data.OpenRouterModelsRepository
import com.hpz.llmdockchat.data.ProviderModelsRepository
import com.hpz.llmdockchat.data.ServicesRepository
import com.hpz.llmdockchat.data.ServicesStreamRepository
import com.hpz.llmdockchat.data.model.MessageRole
import com.hpz.llmdockchat.data.model.ModelRef
import com.hpz.llmdockchat.testing.NoOpConversationAttachments
import com.hpz.llmdockchat.testing.NoOpAutoSendClaims
import com.hpz.llmdockchat.testing.FakeDraftStore
import com.hpz.llmdockchat.testing.FakeServerUrlStore
import com.hpz.llmdockchat.testing.FakeSseTransport
import com.hpz.llmdockchat.testing.FakeTokenStore
import com.hpz.llmdockchat.testing.baseUrl
import com.hpz.llmdockchat.testing.readFixture
import com.hpz.llmdockchat.testing.quiesceAndRelease
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import java.util.concurrent.Executors
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * The run lifecycle as the thread screen sees it.
 *
 * The stream is a [FakeSseTransport] so frame timing is deterministic; the JSON
 * calls — the load, the refetch every terminal triggers, the cancel — go
 * through a real [MockWebServer], because *whether a cancel request was sent*
 * is exactly what that rule turns on.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThreadViewModelTest {

    private lateinit var server: MockWebServer
    private lateinit var transport: FakeSseTransport
    private lateinit var servicesTransport: FakeSseTransport
    private lateinit var drafts: FakeDraftStore
    private lateinit var repository: ChatRepository
    private lateinit var servicesStreamRepository: ServicesStreamRepository
    private lateinit var servicesRepository: ServicesRepository
    private lateinit var openRouterModelsRepository: OpenRouterModelsRepository
    private lateinit var providerModelsRepository: ProviderModelsRepository
    private lateinit var conversationsRepository: ConversationsRepository
    private lateinit var mcpServersRepository: McpServersRepository
    private lateinit var promptsRepository: PromptsRepository
    private val store = ViewModelStore()

    private val mainExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-main") }

    @Before
    fun setUp() {
        Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
        server = MockWebServer()
        server.start()
        transport = FakeSseTransport()
        servicesTransport = FakeSseTransport()
        drafts = FakeDraftStore()
        val urlStore = FakeServerUrlStore(baseUrl(server.url("/").toString()))
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(FakeTokenStore("totp-test"), SessionState()))
            .authenticator(SessionAuthenticator(FakeTokenStore("totp-test"), SessionState(), Reauthenticator.NoCredential))
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        repository = ChatRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO), transport)
        servicesStreamRepository = ServicesStreamRepository(servicesTransport)
        // Inert on purpose. These tests are not about the ladder, and a live one would
        // consume a queued MockWebServer response and move every takeRequest() assertion,
        // so the ladder read is pointed at a store with no URL — which fails fast, keeps
        // the last known (empty) map, and leaves the queue for the calls under test.
        servicesRepository = ServicesRepository(ApiClient(client, FakeServerUrlStore(), ApiJson, Dispatchers.IO))
        openRouterModelsRepository = OpenRouterModelsRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
        providerModelsRepository = ProviderModelsRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
        conversationsRepository = ConversationsRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
        mcpServersRepository = McpServersRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
        promptsRepository = PromptsRepository(ApiClient(client, urlStore, ApiJson, Dispatchers.IO))
    }

    @After
    fun tearDown() {
        store.clear()
        server.close()
        mainExecutor.quiesceAndRelease()
        Dispatchers.resetMain()
    }

    private fun conversation(fixture: String = "conversation_completed.json") =
        server.enqueue(MockResponse.Builder().body(readFixture(fixture)).build())

    /**
     * Built through a [ViewModelStore] rather than by calling the constructor,
     * so `store.clear()` reaches `onCleared()` and cancels `viewModelScope` —
     * which is exactly what leaving the screen does, and what that rule is about.
     */
    private fun viewModel(): ThreadViewModel = ViewModelProvider.create(
        store,
        viewModelFactory {
            initializer {
                ThreadViewModel(
                    conversationId = CONVERSATION_ID,
                    repository = repository,
                    drafts = drafts,
                    conversationAttachments = NoOpConversationAttachments(),
                    autoSendClaims = NoOpAutoSendClaims(),
                    servicesStreamRepository = servicesStreamRepository,
                    servicesRepository = servicesRepository,
                    openRouterModelsRepository = openRouterModelsRepository,
                    providerModelsRepository = providerModelsRepository,
                    conversationsRepository = conversationsRepository,
                    mcpServersRepository = mcpServersRepository,
                    promptsRepository = promptsRepository,
                    // Zero so a flush is still scheduled through the
                    // dispatcher; the window itself is asserted in
                    // ThreadCoalescingTest.
                    coalesceWindowMs = 0,
                )
            }
        },
    )[ThreadViewModel::class]

    /**
     * Real time on a single-threaded Main, not a test scheduler. The stream is
     * faked but every JSON call is real IO against MockWebServer, and virtual
     * time races past a real socket — a `withTimeout` on the test scheduler
     * fires before the loopback request it is waiting for has even landed.
     * Single-threaded because that is what Main is.
     */
    private fun threadTest(body: suspend CoroutineScope.() -> Unit) = runBlocking { body() }

    private suspend fun ThreadViewModel.awaitLoaded(): ThreadUiState.Loaded =
        withTimeout(10_000) { state.first { it is ThreadUiState.Loaded } as ThreadUiState.Loaded }

    private suspend fun ThreadViewModel.awaitState(
        predicate: (ThreadUiState.Loaded) -> Boolean,
    ): ThreadUiState.Loaded = withTimeout(10_000) {
        state.first { it is ThreadUiState.Loaded && predicate(it) } as ThreadUiState.Loaded
    }

    // -- the user's message renders first ---------------------------

    @Test
    fun `the user's message shows before the first token, and never in the message list`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED)
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        viewModel.onComposerChange("what is a transistor")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming?.userMessage != null }
        assertEquals("what is a transistor", state.thread.streaming?.userMessage?.content)
        // `messages` still holds only what the server sent.
        assertEquals(2, state.thread.messages.size)
        assertTrue(state.thread.messages.none { it.content == "what is a transistor" })
        assertEquals("", state.composer)
    }

    @Test
    fun `send is unavailable while a run is active in this thread`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED)
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("first")
        viewModel.send()

        val state = viewModel.awaitState { it.runActive }
        assertFalse(state.canSend)
    }

    /**
     * The server rolls the user message back on a 409, so the client must too —
     * a phantom turn in the thread would be a message that does not exist.
     */
    @Test
    fun `a 409 leaves no phantom user message and puts the text back in the composer`() = threadTest {
        conversation()
        transport.failWith = ApiException(
            AppError.Http(409, "A run is already active for this conversation", fromServer = true),
        )
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        viewModel.onComposerChange("second turn")
        viewModel.send()

        val state = viewModel.awaitState { it.actionError != null }
        assertEquals("A run is already active for this conversation", state.actionError)
        assertNull(state.thread.streaming)
        assertEquals(2, state.thread.messages.size)
        assertEquals("second turn", state.composer)
        assertEquals("second turn", drafts.saved[CONVERSATION_ID])
    }

    // -- streamed text is separate state -----------------------

    @Test
    fun `deltas accumulate on the streaming turn, not into the message list`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("Hel"), delta("lo"), delta(" there"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hi")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming?.content == "Hello there" }
        assertEquals(2, state.thread.messages.size)
    }

    @Test
    fun `reasoning is accumulated separately and never mixed into the answer`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, reasoningDelta("think"), reasoningDelta("ing"), delta("answer"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hi")
        viewModel.send()

        val turn = viewModel.awaitState { it.thread.streaming?.content == "answer" }.thread.streaming!!
        assertEquals("thinking", turn.reasoning)
        assertEquals("answer", turn.content)
    }

    /** The replay chunk carries both halves at once, and must not be split wrongly. */
    @Test
    fun `a coalesced replay delta lands as one chunk of each kind`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"choices": [{"delta": {"content": "abc", "reasoning_content": "why"}}]}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hi")
        viewModel.send()

        val turn = viewModel.awaitState { it.thread.streaming?.content == "abc" }.thread.streaming!!
        assertEquals("why", turn.reasoning)
    }

    // -- tool calls -------------------------------------------------

    @Test
    fun `a pending call becomes one card that gains its arguments and result in place`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "tool_call_pending", "index": 0, "name": "sympy-math__differentiate"}""",
            """{"type": "tool_call", "name": "differentiate", "arguments": {"expression": "x**3"}, "server_id": "sympy-math"}""",
            """{"type": "tool_result", "name": "differentiate", "result": "3*x**2", "server_id": "sympy-math"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("differentiate")
        viewModel.send()

        val calls = viewModel.awaitState { it.thread.streaming?.toolCalls?.firstOrNull()?.result != null }
            .thread.streaming!!.toolCalls
        assertEquals(1, calls.size)
        assertEquals("differentiate", calls.single().name)
        assertEquals("sympy-math", calls.single().serverId)
        assertTrue(calls.single().arguments!!.contains("x**3"))
        assertEquals("3*x**2", calls.single().result)
    }

    @Test
    fun `two calls in one turn stay two cards, in order`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "tool_call", "name": "alpha", "arguments": {}, "server_id": "s"}""",
            """{"type": "tool_result", "name": "alpha", "result": "1", "server_id": "s"}""",
            """{"type": "tool_call", "name": "beta", "arguments": {}, "server_id": "s"}""",
            """{"type": "tool_result", "name": "beta", "result": "2", "server_id": "s"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("go")
        viewModel.send()

        val calls = viewModel.awaitState {
            it.thread.streaming?.toolCalls?.let { calls -> calls.size == 2 && calls.last().result != null } == true
        }.thread.streaming!!.toolCalls
        assertEquals(listOf("alpha", "beta"), calls.map { it.name })
        assertEquals(listOf("1", "2"), calls.map { it.result })
    }

    @Test
    fun `repeated pending frames for one index stay one card`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "tool_call_pending", "index": 0, "name": "sympy-math__diff"}""",
            """{"type": "tool_call_pending", "index": 0, "name": "sympy-math__differentiate"}""",
            """{"type": "tool_call_pending", "index": 0, "name": "sympy-math__differentiate", "args_len": 700}""",
            """{"type": "tool_call", "name": "differentiate", "arguments": {"expression": "x**3"}, "server_id": "sympy-math"}""",
            """{"type": "tool_result", "name": "differentiate", "result": "3*x**2", "server_id": "sympy-math"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("differentiate")
        viewModel.send()

        val calls = viewModel.awaitState { it.thread.streaming?.toolCalls?.lastOrNull()?.result != null }
            .thread.streaming!!.toolCalls
        assertEquals(1, calls.size)
        assertEquals("differentiate", calls.single().name)
        assertEquals("sympy-math", calls.single().serverId)
        assertTrue(calls.single().arguments!!.contains("x**3"))
        assertEquals("3*x**2", calls.single().result)
    }

    @Test
    fun `two same-name calls keep their results in arrival order`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "tool_call_pending", "index": 0, "name": "fs__read_file"}""",
            """{"type": "tool_call_pending", "index": 1, "name": "fs__read_file"}""",
            """{"type": "tool_call", "name": "read_file", "arguments": {"path": "/a"}, "server_id": "fs"}""",
            """{"type": "tool_result", "name": "read_file", "result": "AAA", "server_id": "fs"}""",
            """{"type": "tool_call", "name": "read_file", "arguments": {"path": "/b"}, "server_id": "fs"}""",
            """{"type": "tool_result", "name": "read_file", "result": "BBB", "server_id": "fs"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("read both")
        viewModel.send()

        val calls = viewModel.awaitState {
            it.thread.streaming?.toolCalls?.let { calls -> calls.size == 2 && calls.last().result != null } == true
        }.thread.streaming!!.toolCalls
        assertEquals(listOf("AAA", "BBB"), calls.map { it.result })
        assertTrue(calls[0].arguments!!.contains("/a"))
        assertTrue(calls[1].arguments!!.contains("/b"))
    }

    @Test
    fun `a second round reusing index zero gets a fresh card`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "tool_call_pending", "index": 0, "name": "fs__read_file"}""",
            """{"type": "tool_call", "name": "read_file", "arguments": {"path": "/a"}, "server_id": "fs"}""",
            """{"type": "tool_result", "name": "read_file", "result": "AAA", "server_id": "fs"}""",
            // Second round — the wire index restarts at 0.
            """{"type": "tool_call_pending", "index": 0, "name": "fs__read_file"}""",
            """{"type": "tool_call", "name": "read_file", "arguments": {"path": "/b"}, "server_id": "fs"}""",
            """{"type": "tool_result", "name": "read_file", "result": "BBB", "server_id": "fs"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("read both")
        viewModel.send()

        val calls = viewModel.awaitState {
            it.thread.streaming?.toolCalls?.let { calls -> calls.size == 2 && calls.last().result != null } == true
        }.thread.streaming!!.toolCalls
        assertEquals(listOf("AAA", "BBB"), calls.map { it.result })
        assertTrue(calls[0].arguments!!.contains("/a"))
        assertTrue(calls[1].arguments!!.contains("/b"))
    }

    @Test
    fun `a parse warning is carried on the turn`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "parse_warning", "kind": "silent_drop", "snippet": "", "description": "Parser dropped a malformed tool call"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("go")
        viewModel.send()

        val warning = viewModel.awaitState { it.thread.streaming?.parseWarning != null }.thread.streaming!!.parseWarning!!
        assertEquals("Parser dropped a malformed tool call", warning.displayText)
    }

    // -- artifact frames land on the streaming turn --------------

    @Test
    fun `an artifact frame is carried on the streaming turn as it arrives`() = threadTest {
        conversation()
        transport.payloads = listOf(
            RUN_STARTED,
            """{"type": "artifact", "artifact_type": "svg", "title": "Circuit Diagram", "content": "<svg></svg>"}""",
        )
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("draw it")
        viewModel.send()

        val artifacts = viewModel.awaitState { it.thread.streaming?.artifacts?.isNotEmpty() == true }
            .thread.streaming!!.artifacts
        assertEquals(1, artifacts.size)
        assertEquals("svg", artifacts.single().type)
        assertEquals("Circuit Diagram", artifacts.single().title)
        assertEquals("<svg></svg>", artifacts.single().content)
    }

    // -- completion and title ---------------------------------------

    @Test
    fun `on message_saved the server's message replaces the streamed text`() = threadTest {
        conversation()
        // The stream carries "hello"; the server has "hello there". After the
        // terminal, what is on screen must be the server's, not the client's.
        transport.payloads = listOf(RUN_STARTED, delta("hello"), DONE, MESSAGE_SAVED)
        conversation() // the refetch every terminal triggers
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hi")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming == null }
        assertEquals(2, state.thread.messages.size)
        assertEquals(MessageRole.ASSISTANT, state.thread.messages.last().role)
        assertEquals("hello there", state.thread.messages.last().content)
    }

    /** `[DONE]` does not end the stream — the title frame arrives after it. */
    @Test
    fun `a conversation_updated frame after message_saved retitles the thread`() = threadTest {
        conversation("conversation_untitled.json")
        transport.payloads = listOf(
            RUN_STARTED,
            delta("hello"),
            DONE,
            MESSAGE_SAVED,
            """{"type": "conversation_updated", "id": "$CONVERSATION_ID", "title": "Greeting test"}""",
        )
        conversation("conversation_untitled.json")
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hi")
        viewModel.send()

        // The title lands during the drain phase, while the turn is still on
        // screen — the stream is deliberately still open at that point.
        viewModel.awaitState { it.conversation.title == "Greeting test" }
        viewModel.awaitState { it.thread.streaming == null }
    }

    // -- failure ----------------------------------------------------

    @Test
    fun `an error frame drops the streamed turn and surfaces the persisted run error`() = threadTest {
        conversation("conversation_failed_run.json")
        transport.payloads = listOf(RUN_STARTED, ERROR_FRAME)
        conversation("conversation_failed_run.json")
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("hello")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming == null && it.runError != null }
        assertEquals(
            "Service 'llamacpp-f04-test-missing' is not reachable. Is it running?",
            state.runError,
        )
        // The thread stays usable once the run is terminal.
        assertFalse(state.runActive)
    }

    /**
     * The other half: a failure keeps the partial. Unlike a cancel,
     * `ChatRunner._fail` persists whatever text accumulated *and* stamps the
     * error onto that same assistant message, so after the refetch the turn is
     * a real message with real text — not an empty bubble with an error note.
     * The fixture is that conversation, recorded from the dashboard's own
     * runner with the model failing mid-answer.
     */
    @Test
    fun `a failure keeps the partial text, with the error on that turn`() = threadTest {
        conversation("conversation_partial_failure.json")
        transport.payloads = listOf(RUN_STARTED, delta(PARTIAL_HEAD), ERROR_FRAME)
        conversation("conversation_partial_failure.json")
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("Write a long essay about the transistor.")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming == null && it.thread.messages.size == 2 }
        val answer = state.thread.messages.last()
        assertEquals(MessageRole.ASSISTANT, answer.role)
        assertTrue("the partial answer was not kept", answer.content.startsWith(PARTIAL_HEAD))
        assertEquals(MODEL_DIED, answer.error)
        assertEquals(MODEL_DIED, state.runError)
        // The error belongs to the message, so the thread must not repeat it as
        // a standalone note as well.
        assertNull(state.actionError)
        assertFalse(state.runActive)
    }

    // -- stop -------------------------------------------------------

    @Test
    fun `stop cancels by conversation with the captured run id`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("Once upon"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        server.takeRequest()
        viewModel.onComposerChange("write an essay")
        viewModel.send()
        viewModel.awaitState { it.thread.streaming?.runId != null }

        server.enqueue(MockResponse.Builder().body("""{"run": {"id": "run-1", "status": "cancelled"}}""").build())
        viewModel.stop()

        val request = withTimeout(10_000) { server.takeRequest() }
        assertEquals("POST", request.method)
        assertEquals("/api/chat/conversations/$CONVERSATION_ID/cancel-active-run", request.url.encodedPath)
        assertEquals("""{"expected_run_id":"run-1"}""", request.body?.utf8())
    }

    /**
     * A cancelled run persists **no** assistant message. The stream just ends;
     * the partial existed only in the client's buffer and must not be presented
     * as a saved turn.
     */
    @Test
    fun `after a cancel the partial answer is dropped and not presented as saved`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("Once upon a time"))
        conversation() // the refetch: the server has no assistant turn for this run
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("write an essay")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming == null }
        assertTrue(state.thread.messages.none { it.content.contains("Once upon") })
        assertNull(state.actionError)
    }

    @Test
    fun `a failed stop re-enables Stop and keeps the streamed partial`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("Once upon"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        server.takeRequest()
        viewModel.onComposerChange("write an essay")
        viewModel.send()
        viewModel.awaitState { it.thread.streaming?.runId != null }

        server.enqueue(
            MockResponse.Builder().code(503).body("""{"error": "cancel unavailable"}""").build(),
        )
        viewModel.stop()

        val state = viewModel.awaitState { it.thread.streaming?.stopping == false && it.actionError != null }
        assertEquals("cancel unavailable", state.actionError)
        assertEquals("Once upon", state.thread.streaming?.content)
        assertTrue("the failed run is still the active one", state.runActive)
    }

    @Test
    fun `a stop retried after a failed stop sends exactly one new cancel`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("Once upon"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        server.takeRequest()
        viewModel.onComposerChange("write an essay")
        viewModel.send()
        viewModel.awaitState { it.thread.streaming?.runId != null }
        server.enqueue(
            MockResponse.Builder().code(503).body("""{"error": "cancel unavailable"}""").build(),
        )
        viewModel.stop()
        viewModel.awaitState { it.thread.streaming?.stopping == false && it.actionError != null }

        server.takeRequest() // the failed first cancel, recorded; drained so the retry is next
        val requestsBeforeRetry = server.requestCount
        server.enqueue(MockResponse.Builder().body("""{"run": {"id": "run-1", "status": "cancelled"}}""").build())
        viewModel.stop()

        val retry = withTimeout(10_000) { server.takeRequest() }
        assertEquals("POST", retry.method)
        assertEquals("/api/chat/conversations/$CONVERSATION_ID/cancel-active-run", retry.url.encodedPath)
        assertEquals("""{"expected_run_id":"run-1"}""", retry.body?.utf8())
        viewModel.awaitState { it.thread.streaming?.stopping == true }
        withTimeout(10_000) {
            while (server.requestCount < requestsBeforeRetry + 1) Thread.sleep(20)
        }
        assertEquals("the retry is one cancel request, not two", requestsBeforeRetry + 1, server.requestCount)
    }

    // -- leaving is not cancelling ---------------------------------

    /**
     * The whole point of the background run model: the app unsubscribes and the
     * server keeps generating. If this ever issues a cancel, every glance at
     * another screen would kill the answer.
     */
    @Test
    fun `clearing the screen's ViewModel cancels the stream and sends no cancel request`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED, delta("still going"))
        transport.stayOpen = true
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        server.takeRequest()
        viewModel.onComposerChange("write an essay")
        viewModel.send()
        viewModel.awaitState { it.thread.streaming?.content == "still going" }
        val requestsBefore = server.requestCount

        store.clear()

        withTimeout(10_000) { transport.cancelled.await() }
        assertNull(
            "leaving the thread must not send a cancel request",
            server.takeRequest(500, TimeUnit.MILLISECONDS),
        )
        assertEquals(requestsBefore, server.requestCount)
    }

    // -- deltas are coalesced ------------------------------

    /**
     * The distinguishing test for coalescing. A thousand tokens are consumed and the
     * UI state is still untouched, because nothing reaches it until the window
     * elapses — an implementation that copied state per token would have
     * published a thousand times before this assertion ran.
     */
    @Test
    fun `a burst of deltas reaches UI state as one update, not one per token`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED) + (1..1000).map { delta("t") }
        transport.stayOpen = true
        val viewModel = viewModelWithWindow(coalesceWindowMs = 60_000)
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("go")
        viewModel.send()

        // Every delta has been consumed by the run layer…
        withTimeout(10_000) { transport.parked.await() }
        // …and none of them has reached the screen.
        val state = viewModel.awaitState { it.thread.streaming?.runId != null }
        assertEquals("", state.thread.streaming?.content)
    }

    @Test
    fun `the coalesced text lands once the window elapses`() = threadTest {
        conversation()
        transport.payloads = listOf(RUN_STARTED) + (1..1000).map { delta("t") }
        transport.stayOpen = true
        val viewModel = viewModelWithWindow(coalesceWindowMs = 1)
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("go")
        viewModel.send()

        val state = viewModel.awaitState { it.thread.streaming?.content?.length == 1000 }
        assertEquals("t".repeat(1000), state.thread.streaming?.content)
    }

    private fun viewModelWithWindow(coalesceWindowMs: Long): ThreadViewModel = ViewModelProvider.create(
        store,
        viewModelFactory {
            initializer {
                ThreadViewModel(
                    CONVERSATION_ID,
                    repository,
                    drafts,
                    NoOpConversationAttachments(),
                    NoOpAutoSendClaims(),
                    null,
                    servicesStreamRepository,
                    servicesRepository,
                    openRouterModelsRepository,
                    providerModelsRepository,
                    conversationsRepository,
                    mcpServersRepository,
                    promptsRepository,
                    coalesceWindowMs,
                )
            }
        },
    )[ThreadViewModel::class]

    // -- the draft --------------------------------------------------

    @Test
    fun `a stored draft is restored when the thread opens, and cleared once sent`() = threadTest {
        drafts.saved[CONVERSATION_ID] = "half-written question"
        conversation()
        val viewModel = viewModel()
        viewModel.load()

        assertEquals("half-written question", viewModel.awaitLoaded().composer)

        transport.payloads = listOf(RUN_STARTED)
        transport.stayOpen = true
        viewModel.send()
        viewModel.awaitState { it.thread.streaming != null }
        assertFalse(CONVERSATION_ID in drafts.saved)
    }

    @Test
    fun `typing is persisted so it survives the screen being destroyed`() = threadTest {
        conversation()
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        viewModel.onComposerChange("survives a 401")

        assertEquals("survives a 401", drafts.saved[CONVERSATION_ID])
    }

    // -- switch model -------------------------------------------------

    @Test
    fun `openModelPicker subscribes to the live services stream, closeModelPicker cancels it`() = threadTest {
        conversation()
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        server.enqueue(MockResponse.Builder().body("""{"configured": false, "current": []}""").build())
        server.enqueue(MockResponse.Builder().body("""{"providers": []}""").build())
        servicesTransport.payloads = listOf(SNAPSHOT_ONE_SERVICE)
        // A real `/api/services/stream` connection never completes on its own —
        // `stayOpen` matches that, so the only way this test's `cancelled`
        // assertion below can pass is `closeModelPicker` actually reaching the
        // collector, not the flow having already finished on its own.
        servicesTransport.stayOpen = true
        viewModel.openModelPicker()

        val withServices = viewModel.awaitState { it.modelPicker?.services?.isNotEmpty() == true }
        assertEquals("llamacpp-a", withServices.modelPicker?.services?.first()?.name)

        viewModel.closeModelPicker()
        assertNull((viewModel.state.value as ThreadUiState.Loaded).modelPicker)

        // Proof `modelPickerJob.cancel()` reaches all the way down to the
        // transport, not just flips a state flag while a reconnect loop keeps
        // polling every `RECONNECT_DELAY_MS` behind the scenes.
        withTimeout(2_000) { servicesTransport.cancelled.await() }
        assertEquals(1, servicesTransport.requests.size)
    }

    @Test
    fun `switchModel PUTs the new main_service and reloads, updating the header`() = threadTest {
        conversation()
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        server.enqueue(MockResponse.Builder().body("""{"id": "$CONVERSATION_ID"}""").build())
        conversation(fixture = "conversation_after_switch.json")

        viewModel.switchModel(ModelRef.Local("vllm-qwen3-6-27b-fp8"))

        val updated = viewModel.awaitState { it.conversation.modelRef == ModelRef.Local("vllm-qwen3-6-27b-fp8") }
        assertNull(updated.modelPicker) // switching closes the sheet on success

        server.takeRequest() // load()'s own GET, issued first
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("""{"main_service":"vllm-qwen3-6-27b-fp8"}""", put.body?.utf8())
    }

    @Test
    fun `switchModel is refused outright while a run is active`() = threadTest {
        conversation()
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()
        viewModel.onComposerChange("go")
        transport.payloads = listOf(RUN_STARTED)
        transport.stayOpen = true
        viewModel.send()
        viewModel.awaitState { it.runActive }

        viewModel.switchModel(ModelRef.Local("vllm-qwen3-6-27b-fp8"))

        // Nothing beyond the load's own GET reached the server — `send` goes
        // through the fake stream transport, not MockWebServer, and the guard
        // means switchModel never even tries to PUT.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `switchModel's failure keeps the sheet open and surfaces the server's message`() = threadTest {
        conversation()
        val viewModel = viewModel()
        viewModel.load()
        viewModel.awaitLoaded()

        server.enqueue(MockResponse.Builder().body("""{"configured": false, "current": []}""").build())
        server.enqueue(MockResponse.Builder().body(readFixture("provider_models.json")).build())
        viewModel.openModelPicker()
        viewModel.awaitState { it.modelPicker?.providerGroups?.isNotEmpty() == true }

        server.enqueue(
            MockResponse.Builder().code(409).body("""{"error": "A run is already active for this conversation"}""").build(),
        )
        viewModel.switchModel(ModelRef.Local("vllm-qwen3-6-27b-fp8"))

        val failed = viewModel.awaitState { it.actionError != null }
        assertEquals("A run is already active for this conversation", failed.actionError)
        assertTrue(failed.modelPicker != null) // the sheet is not dismissed on failure
    }

    private companion object {
        const val CONVERSATION_ID = "39dc7f47-91da-4a0f-b731-59f507a12c1b"
        const val SNAPSHOT_ONE_SERVICE = """{"type":"snapshot","data":{"services":[
            {"name":"llamacpp-a","status":"running","kind":"chat","host_port":3301,"favorite":false}
        ],"total":1,"running":1,"stopped":0}}"""
        const val RUN_STARTED = """{"type": "run_started", "run_id": "run-1"}"""
        const val DONE = "[DONE]"
        const val MESSAGE_SAVED = """{"type": "message_saved", "message_id": "m2", "seq": 2}"""
        const val ERROR_FRAME =
            """{"error": "Service 'llamacpp-f04-test-missing' is not reachable. Is it running?"}"""

        /** As recorded in `conversation_partial_failure.json`. */
        const val PARTIAL_HEAD = "The transistor was invented at Bell Labs in 1947"
        const val MODEL_DIED = "Model returned HTTP 500: llama server terminated unexpectedly"

        fun delta(text: String) = """{"choices":[{"index":0,"delta":{"content":"$text"}}]}"""
        fun reasoningDelta(text: String) = """{"choices":[{"index":0,"delta":{"reasoning_content":"$text"}}]}"""
    }
}
