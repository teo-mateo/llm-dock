package com.hpz.llmdockchat.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.hpz.llmdockchat.core.auth.AuthService
import com.hpz.llmdockchat.core.auth.CredentialReauthenticator
import com.hpz.llmdockchat.core.auth.CredentialStore
import com.hpz.llmdockchat.core.auth.DataStoreCredentialStore
import com.hpz.llmdockchat.core.auth.DataStoreTokenStore
import com.hpz.llmdockchat.core.auth.KeystoreSecretCipher
import com.hpz.llmdockchat.core.auth.ReauthenticatorHolder
import com.hpz.llmdockchat.core.auth.SecretCipher
import com.hpz.llmdockchat.core.auth.SessionManager
import com.hpz.llmdockchat.core.auth.SessionState
import com.hpz.llmdockchat.core.auth.TokenStore
import com.hpz.llmdockchat.core.net.ApiClient
import com.hpz.llmdockchat.core.net.ApiJson
import com.hpz.llmdockchat.core.net.AuthInterceptor
import com.hpz.llmdockchat.core.net.DataStoreServerUrlStore
import com.hpz.llmdockchat.core.net.OkHttpSseTransport
import com.hpz.llmdockchat.core.net.ServerUrlStore
import com.hpz.llmdockchat.core.net.SessionAuthenticator
import com.hpz.llmdockchat.core.net.SseTransport
import com.hpz.llmdockchat.core.prefs.DataStoreDraftStore
import com.hpz.llmdockchat.core.prefs.ChatAppearance
import com.hpz.llmdockchat.core.prefs.DataStoreChatAppearance
import com.hpz.llmdockchat.core.prefs.DataStorePiTextAppearance
import com.hpz.llmdockchat.core.prefs.PiTextAppearance
import com.hpz.llmdockchat.core.prefs.DataStoreEditStateStore
import com.hpz.llmdockchat.core.prefs.DataStoreNewChatPreferences
import com.hpz.llmdockchat.core.prefs.valueOrNull
import com.hpz.llmdockchat.core.prefs.Stored
import com.hpz.llmdockchat.feature.pi.PiSessionCache
import com.hpz.llmdockchat.feature.pi.PiSessionSnapshotStore
import com.hpz.llmdockchat.feature.pi.PiSessionRuntime
import com.hpz.llmdockchat.data.model.PiSessionKey
import com.hpz.llmdockchat.core.prefs.DraftStore
import com.hpz.llmdockchat.core.prefs.EditStateStore
import com.hpz.llmdockchat.core.prefs.NewChatPreferences
import com.hpz.llmdockchat.data.ChatRepository
import com.hpz.llmdockchat.data.ConversationsRepository
import com.hpz.llmdockchat.data.GpuStreamRepository
import com.hpz.llmdockchat.data.LogsStreamRepository
import com.hpz.llmdockchat.data.HealthRepository
import com.hpz.llmdockchat.data.McpServersRepository
import com.hpz.llmdockchat.data.OpenRouterModelsRepository
import com.hpz.llmdockchat.data.PiAttachmentsRepository
import com.hpz.llmdockchat.data.PiCommandsRepository
import com.hpz.llmdockchat.data.PiSessionDeleteRepository
import com.hpz.llmdockchat.data.PiSessionEventsRepository
import com.hpz.llmdockchat.data.PiSessionsRepository
import com.hpz.llmdockchat.data.ProviderModelsRepository
import com.hpz.llmdockchat.data.PromptsRepository
import com.hpz.llmdockchat.data.ReachabilityRepository
import com.hpz.llmdockchat.data.ServicesRepository
import com.hpz.llmdockchat.data.ServicesStreamRepository
import com.hpz.llmdockchat.core.attachment.AttachmentReader
import com.hpz.llmdockchat.core.attachment.ContentResolverAttachmentReader
import com.hpz.llmdockchat.feature.share.SharedDraftStore
import com.hpz.llmdockchat.feature.share.ShareIntakeCoordinator
import com.hpz.llmdockchat.core.attachment.AttachmentImporter
import com.hpz.llmdockchat.feature.share.SummarizeCoordinator
import com.hpz.llmdockchat.feature.share.SummarizeLauncher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import java.io.File
import java.time.Duration

/**
 * A corrupt preferences file is replaced rather than thrown from. Everything
 * stored here — a server address, a session token and an encrypted credential —
 * is re-enterable, so recovering silently beats failing every read.
 */
private val Context.llmDockDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "llm_dock",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * The whole object graph, built once in `Application`. Manual
 * because the graph is this small; Hilt stays available if it stops being.
 */
class AppContainer(
    context: Context,
    val dispatchers: AppDispatchers = AppDispatchers(),
    cipher: SecretCipher = KeystoreSecretCipher(),
) {
    val appScope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val dataStore = context.applicationContext.llmDockDataStore

    val sessionState: SessionState = SessionState(onInvalidated = { piSessionCache.invalidate() })
    val serverUrlStore: ServerUrlStore = DataStoreServerUrlStore(dataStore, appScope, onChanged = { piSessionCache.invalidate() })
    val tokenStore: TokenStore = DataStoreTokenStore(dataStore, appScope, cipher, serverUrlStore)
    val credentialStore: CredentialStore = DataStoreCredentialStore(dataStore, appScope, cipher, serverUrlStore)

    /** Breaks the cycle: the HTTP stack exists before anything that can log in. */
    private val reauthenticatorHolder = ReauthenticatorHolder()

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(AuthInterceptor(tokenStore, sessionState, reauthenticatorHolder, serverUrlStore))
        .authenticator(SessionAuthenticator(tokenStore, sessionState, reauthenticatorHolder, serverUrlStore))
        .connectTimeout(Duration.ofSeconds(15))
        .readTimeout(Duration.ofSeconds(30))
        .build()

    /**
     * Shares the connection pool and dispatcher, but never times out a read:
     * a stream can be quiet for minutes between keepalives.
     */
    private val streamingClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(Duration.ZERO)
        .build()

    /**
     * The reachability check must not leave the user watching a spinner while a
     * wrong address runs out the ordinary 15 s connect timeout; the check is
      * allowed a few seconds.
     */
    private val probeClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .readTimeout(Duration.ofSeconds(3))
        .callTimeout(Duration.ofSeconds(5))
        .build()

    val apiClient = ApiClient(httpClient, serverUrlStore, ApiJson, dispatchers.io)
    val sseTransport: SseTransport = OkHttpSseTransport(streamingClient, serverUrlStore, dispatchers.io)

    val authService = AuthService(apiClient)
    val healthRepository = HealthRepository(
        ApiClient(probeClient, serverUrlStore, ApiJson, dispatchers.io),
    )
    val reachabilityRepository = ReachabilityRepository(healthRepository)
    val conversationsRepository = ConversationsRepository(apiClient)
    val chatRepository = ChatRepository(apiClient, sseTransport)
    val servicesRepository = ServicesRepository(apiClient)
    val servicesStreamRepository = ServicesStreamRepository(sseTransport)
    private val piSnapshotStore = PiSessionSnapshotStore(
        File(context.applicationContext.cacheDir, "pi-sessions"), appScope, dispatchers.io,
    )
    internal val piSessionCache: PiSessionCache = PiSessionCache(
        piSnapshotStore, appScope,
        server = { serverUrlStore.baseUrl.value.valueOrNull },
        authorized = {
            val server = serverUrlStore.baseUrl.value.valueOrNull
            !sessionState.authenticationRequired.value && server != null &&
                tokenStore.token.value !is Stored.Loading && credentialStore.hasCredential.value !is Stored.Loading &&
                (tokenStore.current(server) != null || credentialStore.current(server) != null)
        },
    )
    val piSessionsRepository = PiSessionsRepository(sseTransport, serverUrlStore, piSessionCache::remove)
    val piSessionEventsRepository = PiSessionEventsRepository(sseTransport)
    val piCommandsRepository = PiCommandsRepository(apiClient)
    val piAttachmentsRepository = PiAttachmentsRepository(apiClient)
    val piSessionDeleteRepository = PiSessionDeleteRepository(apiClient, serverUrlStore, piSessionCache::remove, dispatchers.io)
    val gpuStreamRepository = GpuStreamRepository(sseTransport)
    val logsStreamRepository = LogsStreamRepository(sseTransport)
    val promptsRepository = PromptsRepository(apiClient)
    val mcpServersRepository = McpServersRepository(apiClient)
    val openRouterModelsRepository = OpenRouterModelsRepository(apiClient)
    val providerModelsRepository = ProviderModelsRepository(apiClient)
    val newChatPreferences: NewChatPreferences = DataStoreNewChatPreferences(dataStore, appScope)

    val chatAppearance: ChatAppearance = DataStoreChatAppearance(dataStore, appScope)
    val piTextAppearance: PiTextAppearance = DataStorePiTextAppearance(dataStore, appScope)
    val draftStore: DraftStore = DataStoreDraftStore(dataStore, appScope)
    val editStateStore: EditStateStore = DataStoreEditStateStore(dataStore, appScope)

    // One instance, so no entry point that turns a `content://` Uri into bytes
    // decides for itself which thread to do it on.
    val attachmentReader: AttachmentReader =
        ContentResolverAttachmentReader(context.applicationContext.contentResolver)

    /** Staged share content. Cache-dir files, so it survives process death but never a backup. */
    val sharedDraftStore: SharedDraftStore = SharedDraftStore(
        File(context.applicationContext.cacheDir, "shared-drafts"),
        appScope,
    )

    val attachmentImporter: AttachmentImporter =
        AttachmentImporter(attachmentReader, dispatchers.io)

    val shareIntake: ShareIntakeCoordinator = ShareIntakeCoordinator(
        scope = appScope,
        reader = attachmentReader,
        store = sharedDraftStore,
        io = dispatchers.io,
    )

    /** The share picker's summarize path: create, tools, claim. */
    val summarizeLauncher: SummarizeLauncher = SummarizeCoordinator(
        servicesRepository = servicesRepository,
        openRouterModelsRepository = openRouterModelsRepository,
        providerModelsRepository = providerModelsRepository,
        mcpServersRepository = mcpServersRepository,
        conversationsRepository = conversationsRepository,
        preferences = newChatPreferences,
        store = sharedDraftStore,
    )

    private val reauthenticator = CredentialReauthenticator(
        credentials = credentialStore,
        sessionState = sessionState,
        serverUrlStore = serverUrlStore,
        // OkHttp's `Authenticator` is a blocking callback on a network thread.
        // `/api/auth/session` is exempt from both the interceptor and the
        // authenticator, so this cannot recurse into itself.
        exchange = { credential, server -> runBlocking { authService.signIn(credential, checkNotNull(server)) } },
    )

    val sessionManager = SessionManager(
        serverUrlStore = serverUrlStore,
        tokenStore = tokenStore,
        credentials = credentialStore,
        sessionState = sessionState,
        authService = authService,
        reauthenticator = reauthenticator,
        onSessionChanging = piSessionCache::invalidate,
    )

    internal fun piSessionRuntime(key: PiSessionKey) = PiSessionRuntime(
        key, piSessionEventsRepository, piSessionCache, dispatchers.default,
    )

    init {
        reauthenticatorHolder.delegate = reauthenticator
    }
}
