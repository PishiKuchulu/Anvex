package com.anvex.app.vm

import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anvex.core.ai.AiError
import com.anvex.core.ai.ProviderCapabilities
import com.anvex.core.android.AppGraph
import com.anvex.core.android.fs.RealProjectFileSystem
import com.anvex.core.android.runtime.pi.PiEngine
import com.anvex.core.android.runtime.pi.PiProviderMapping
import com.anvex.core.android.session.AgentUiState
import com.anvex.core.engine.PathSanitizer
import com.anvex.core.model.AttachmentKind
import com.anvex.core.model.AttachmentMeta
import com.anvex.core.model.ChatMessage
import com.anvex.core.model.MessageRole
import com.anvex.core.model.ProviderConfig
import com.anvex.core.model.ThinkingLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * v4.4.6: project-less direct chat, powered exclusively by the Pi engine with
 * `noTools = true`. Conversations are message threads stored under synthetic
 * ids ("direct/<uuid>") against an app-private sandbox directory per
 * conversation so attachments have somewhere real to live.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DirectChatViewModel : ViewModel() {

    data class Conversation(
        val id: String,
        val title: String,
        val lastAt: Long,
        val count: Int,
        val pinned: Boolean = false,
        val archived: Boolean = false,
    )

    data class PreparedAttachments(
        val payloads: List<com.anvex.core.ai.ChatAttachment>,
        val metadata: List<AttachmentMeta>,
        val error: String? = null,
    )

    companion object {
        const val PREFIX = "direct/"
        private const val MAX_ATTACHMENTS = 5
        private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
        private const val MAX_FILE_BYTES = 10L * 1024 * 1024
        private const val MAX_TOTAL_ATTACHMENT_BYTES = 20L * 1024 * 1024
        private const val MAX_TEXT_CHARS = 1_000_000
        private const val MAX_ATTACHMENT_CONTEXT_CHARS = 120_000
        private const val MAX_PDF_PAGES = 6
        private const val MAX_PDF_PAGE_WIDTH_PX = 1200
        private val EXACT_TEXT_FILENAMES = setOf("Makefile", "Dockerfile", "README", "LICENSE")
        private val TEXT_EXTENSIONS = setOf(
            "txt", "md", "markdown", "json", "xml", "csv", "html", "htm", "css",
            "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "java", "py", "rb",
            "go", "rs", "yaml", "yml", "toml", "gradle", "kts",
            "c", "h", "cpp", "hpp", "cc", "cxx", "cs", "php", "swift", "dart",
            "sh", "bash", "zsh", "bat", "ps1", "sql", "log", "ini", "cfg", "conf",
            "scss", "sass", "less", "vue", "svelte", "graphql", "gql", "proto",
            "r", "lua", "pl", "ex", "exs", "erl", "clj", "scala", "groovy",
            "tf", "hcl", "srt", "vtt", "ass", "svg", "properties",
            "dockerfile", "makefile", "cmake", "gitignore", "editorconfig", "env",
        )

        fun newId(): String = PREFIX + UUID.randomUUID().toString()
    }

    private val graph = AppGraph.get()

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    private val _archivedConversations = MutableStateFlow<List<Conversation>>(emptyList())
    val archivedConversations: StateFlow<List<Conversation>> = _archivedConversations.asStateFlow()

    // P-01 (audit 2026-11-03): windowed like the project chat — only
    // the newest UI_WINDOW messages of the active conversation are
    // resident; older pages prepend via [loadOlderMessages].
    private val _olderMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private var olderConversationId: String? = null
    private var olderExhausted = false
    private var loadingOlder = false
    private val _hasOlderMessages = MutableStateFlow(false)
    /** True while a [loadOlderMessages] call can still page in history. */
    val hasOlderMessages: StateFlow<Boolean> = _hasOlderMessages.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _piUi = MutableStateFlow(AgentUiState())
    private var piJob: Job? = null

    val sessionState: StateFlow<AgentUiState> = _piUi.asStateFlow()

    /** Lightweight stream snapshot for the thread chrome (mirrors ChatViewModel). */
    val streamActive: StateFlow<Boolean> = sessionState
        .map { s -> s.streaming || s.streamText.isNotEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // P-05 (audit round 2): narrow chrome slices for the screen root.
    // The root used to collect the FULL sessionState, so every 80 ms
    // stream publish recomposed the whole screen even though the root
    // only reads slow-changing fields. Each slice below emits only when
    // its own field changes; the fast-moving stream text/reasoning are
    // collected locally by the streaming bubble instead (the same split
    // ChatScreen already uses).
    val uiStreaming: StateFlow<Boolean> = sessionState
        .map { it.streaming }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val uiStatusLine: StateFlow<String?> = sessionState
        .map { it.statusLine }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val uiError: StateFlow<com.anvex.core.ai.AiError?> = sessionState
        .map { it.error }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val uiContextWarning: StateFlow<String?> = sessionState
        .map { it.contextWarning }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val uiQuickActions: StateFlow<List<com.anvex.core.engine.QuickAction>> = sessionState
        .map { it.quickActions }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** True while the streaming bubble has text or reasoning to show. */
    val uiHasStreamContent: StateFlow<Boolean> = sessionState
        .map { it.streamText.isNotEmpty() || it.streamReasoning.isNotBlank() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _attachmentError = MutableStateFlow<String?>(null)
    val attachmentError: StateFlow<String?> = _attachmentError.asStateFlow()
    fun clearAttachmentError() { _attachmentError.value = null }

    // Surface provider/engine errors when sending.
    private val _sessionError = MutableStateFlow<String?>(null)
    val sessionError: StateFlow<String?> = _sessionError.asStateFlow()

    private val _webOn = MutableStateFlow(false)
    val webSearchOn: StateFlow<Boolean> = _webOn.asStateFlow()
    fun setWebSearch(on: Boolean) { _webOn.value = on }

    val defaultProvider: StateFlow<ProviderConfig?> = graph.providers.observeAll()
        .map { list -> list.firstOrNull { it.isDefault } ?: list.firstOrNull() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val noProviderConfigured: StateFlow<Boolean> = graph.providers.observeAll()
        .map { it.isEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val activeModel: StateFlow<String?> = graph.providers.observeAll()
        .map { list -> (list.firstOrNull { it.isDefault } ?: list.firstOrNull())?.model }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /** All configured providers, for the composer's model switcher. */
    val providerChoices: StateFlow<List<ProviderConfig>> = graph.providers.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** The provider the live session is bound to (the default, else first). */
    val activeProviderId: StateFlow<String?> = graph.providers.observeAll()
        .map { list -> (list.firstOrNull { it.isDefault } ?: list.firstOrNull())?.id }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    /**
     * Composer model switch: making a provider the default is the switch —
     * the init collector rebuilds the session on the new default, and the
     * composer label follows via [activeModel].
     */
    fun switchProvider(id: String) {
        viewModelScope.launch { graph.providers.setDefault(id) }
    }

    /** Multi-model switcher: same expansion as the project chat. */
    val modelChoices: StateFlow<List<ChatViewModel.ModelChoice>> =
        combine(graph.providers.observeAll(), graph.settings.providerModelSets) { providers, sets ->
            expandModelChoices(providers, sets)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Switch to a specific model of a provider (see ChatViewModel). */
    fun switchProviderModel(id: String, model: String) {
        viewModelScope.launch {
            graph.providers.setDefault(id)
            val config = graph.providers.get(id) ?: return@launch
            if (config.model != model) {
                graph.providers.save(config.copy(model = model), null)
            }
        }
    }

    // ---- Drawer search: title match locally, message-content match via
    // the repository's LIKE search (same one Home's project search uses).
    private val _chatQuery = MutableStateFlow("")
    val chatQuery: StateFlow<String> = _chatQuery.asStateFlow()
    private val _contentMatchIds = MutableStateFlow<Set<String>>(emptySet())

    fun setChatQuery(q: String) {
        _chatQuery.value = q
        viewModelScope.launch {
            val needle = q.trim()
            _contentMatchIds.value = if (needle.isEmpty()) {
                emptySet()
            } else {
                runCatching { graph.chat.projectIdsMatching(needle).toSet() }
                    .getOrDefault(emptySet())
            }
        }
    }

    private fun filterConversations(
        list: List<Conversation>,
        q: String,
        ids: Set<String>,
    ): List<Conversation> {
        val needle = q.trim()
        if (needle.isEmpty()) return list
        return list.filter {
            it.title.contains(needle, ignoreCase = true) || it.id in ids
        }
    }

    val visibleConversations: StateFlow<List<Conversation>> =
        kotlinx.coroutines.flow.combine(_conversations, _chatQuery, _contentMatchIds) { list, q, ids ->
            filterConversations(list, q, ids)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val visibleArchivedConversations: StateFlow<List<Conversation>> =
        kotlinx.coroutines.flow.combine(_archivedConversations, _chatQuery, _contentMatchIds) { list, q, ids ->
            filterConversations(list, q, ids)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val webSearchAvailable: StateFlow<Boolean> = defaultProvider
        .map { p -> p != null && ProviderCapabilities.webSearch(p.kind) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        viewModelScope.launch {
            graph.providers.observeAll()
                .map { list -> list.firstOrNull { it.isDefault } ?: list.firstOrNull() }
                .collect { config ->
                    if (config != null) {
                        val runtime = runCatching { graph.providers.runtimeConfig(config.id) }.getOrNull()
                        _sessionError.value = if (runtime == null) {
                            "The provider could not be started (its saved key could not be read). Open Providers and re-save it."
                        } else null
                    } else {
                        _sessionError.value = null
                    }
                }
        }
        viewModelScope.launch {
            _activeId
                .flatMapLatest { id ->
                    if (id == null) flowOf(emptyList())
                    else graph.chat.observeRecentForProject(id)
                }
                .collect { recent ->
                    // Older pages belong to one conversation only; a
                    // switch drops them (activate() resets the state,
                    // this guard covers the init-time activation too).
                    val prefix = if (olderConversationId == _activeId.value) _olderMessages.value else emptyList()
                    _messages.value = (prefix + recent).distinctBy { it.id }
                    if (!olderExhausted) {
                        _hasOlderMessages.value =
                            recent.size >= com.anvex.core.android.repo.ChatRepository.UI_WINDOW || prefix.isNotEmpty()
                    }
                }
        }
        viewModelScope.launch {
            messages.collectLatest { refreshConversations() }
        }
        viewModelScope.launch {
            // Ensure there is always an active conversation to type into —
            // the most recent one, or a fresh id when there are none.
            refreshConversations(force = true)
            if (_activeId.value == null) {
                _activeId.value = _conversations.value.firstOrNull()?.id ?: newId()
            }
        }
    }

    private fun conversationDir(id: String): File =
        File(graph.context.filesDir, "direct-chat/${id.removePrefix(PREFIX)}").apply { mkdirs() }

    private var lastRefreshSignature: String? = null

    private suspend fun refreshConversations(force: Boolean = false) {
        if (!force) {
            // P-06: every message-list emission used to rerun the full
            // 3-queries-per-conversation rebuild even when nothing the
            // list shows had changed. The cheap signature (active
            // conversation + its message tail) skips those no-op
            // rebuilds; meta/delete/init paths force a rebuild. The
            // rebuild itself is now the aggregate query below.
            val msgs = messages.value
            val signature = "${_activeId.value}|${msgs.size}|${msgs.lastOrNull()?.id}|${msgs.lastOrNull()?.createdAt}"
            if (signature == lastRefreshSignature) return
            lastRefreshSignature = signature
        }
        // P-06 (audit 2026-11-03): one aggregate pass + one batch fetch
        // (ChatRepository.directConversationSummaries) replaces the old
        // per-conversation summary/count/lastTime fan-out (3 queries × N).
        val metas = graph.conversationMeta.all()
        val rows = graph.chat.directConversationSummaries().map { summary ->
            val id = summary.projectId
            val first = summary.firstMessage
            val meta = metas[id]
            val derived = first
                ?.takeIf { it.role == com.anvex.core.model.MessageRole.USER }
                ?.content?.trim()?.take(42)
                ?.ifBlank { null }
                ?: first?.content?.trim()?.take(42)?.ifBlank { null }
                ?: "New chat"
            Conversation(
                id,
                meta?.title?.takeIf { it.isNotBlank() } ?: derived,
                summary.lastTime,
                summary.messageCount,
                pinned = meta?.pinned == true,
                archived = meta?.archived == true,
            )
        }.sortedWith(compareByDescending<Conversation> { it.pinned }.thenByDescending { it.lastAt })
        _conversations.value = rows.filter { !it.archived }
        _archivedConversations.value = rows.filter { it.archived }
    }

    /**
     * Updates one conversation's list metadata, preserving the other flags.
     * Plain (non-receiver) transform: a receiver lambda would let the meta's
     * own pinned/archived/title properties shadow the caller's arguments.
     */
    private fun updateMeta(id: String, transform: (com.anvex.core.android.repo.ConversationMeta) -> com.anvex.core.android.repo.ConversationMeta) {
        viewModelScope.launch(Dispatchers.IO) {
            // Atomic (audit 2026-11-03): the transform runs INSIDE the
            // store's DataStore edit (ConversationMetaStore.update), so
            // two rapid meta updates (pin, then archive) can no longer
            // race a stale read-modify-write and lose each other's flags.
            graph.conversationMeta.update(id) { current ->
                transform(current ?: com.anvex.core.android.repo.ConversationMeta(id, null, false, false))
            }
            withContext(Dispatchers.Main) { refreshConversations(force = true) }
        }
    }

    fun setPinned(id: String, pinned: Boolean) =
        updateMeta(id) { it.copy(pinned = pinned) }

    fun setArchived(id: String, archived: Boolean) =
        updateMeta(id) { it.copy(archived = archived) }

    /** Blank renames clear the override, restoring the derived first-message title. */
    fun renameConversation(id: String, title: String) =
        updateMeta(id) { it.copy(title = title.trim().takeIf { it.isNotBlank() }) }

    fun selectConversation(id: String) {
        if (_activeId.value == id) return
        activate(id)
    }

    fun newConversation() {
        activate(newId())
    }

    /** Point at [id]; the init collector closes the old session and rebuilds. */
    private fun activate(id: String) {
        if (_activeId.value != id) {
            // Paged-in older messages belong to the previous conversation.
            _olderMessages.value = emptyList()
            olderConversationId = null
            olderExhausted = false
            _hasOlderMessages.value = false
        }
        _activeId.value = id
    }

    /** Page one window of older messages in front of the loaded ones. */
    fun loadOlderMessages() {
        if (loadingOlder || olderExhausted) return
        val id = _activeId.value ?: return
        val oldest = _messages.value.firstOrNull() ?: return
        loadingOlder = true
        viewModelScope.launch {
            try {
                val older = graph.chat.loadOlder(id, oldest.createdAt, oldest.id)
                // Round 2 (NEW-3): the page belongs to the conversation it
                // was requested for. If the user switched while it was in
                // flight, discard it — the completion used to prepend the
                // old conversation's messages into the newly opened one,
                // bypassing the merge collector's ownership guard.
                if (_activeId.value != id) return@launch
                if (older.size < com.anvex.core.android.repo.ChatRepository.UI_WINDOW) olderExhausted = true
                if (olderExhausted) _hasOlderMessages.value = false
                if (older.isEmpty()) {
                    _hasOlderMessages.value = false
                } else {
                    olderConversationId = id
                    _olderMessages.value = older + _olderMessages.value
                    _messages.value = (older + _messages.value).distinctBy { it.id }
                }
            } finally {
                loadingOlder = false
            }
        }
    }

    override fun onCleared() {
        piJob?.cancel()
        super.onCleared()
    }

    fun deleteConversation(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_activeId.value == id) {
                piJob?.cancel()
                runCatching {
                    kotlinx.coroutines.withTimeoutOrNull(2_000) {
                        _piUi.first { !it.streaming }
                    }
                }
            }
            runCatching { graph.piChatBridge.forget(id) }
            graph.chat.deleteForProject(id)
            graph.conversationMeta.delete(id)
            runCatching { conversationDir(id).deleteRecursively() }
            withContext(Dispatchers.Main) {
                refreshConversations(force = true)
                if (_activeId.value == id) {
                    activate(_conversations.value.firstOrNull()?.id ?: newId())
                }
            }
        }
    }

    fun send(text: String, uris: List<Uri>) {
        if (piJob?.isActive == true) return
        val trimmed = text.trim()
        if (trimmed.isEmpty() && uris.isEmpty()) return
        piJob = viewModelScope.launch {
            val id = _activeId.value ?: newId().also { _activeId.value = it }
            val provider = graph.providers.getDefault()
                ?: graph.providers.observeAll().first().firstOrNull()
            if (provider == null) {
                _attachmentError.value = _sessionError.value
                    ?: "No provider is available yet — add or fix a provider in Settings, then try again."
                return@launch
            }
            val runtime = graph.providers.runtimeConfig(provider.id)
            val thinking = runCatching { graph.settings.settings.first().thinkingLevel }
                .getOrDefault(ThinkingLevel.NORMAL)
            val mapped = runtime?.let { PiProviderMapping.forRuntime(it, thinking) }
            if (runtime == null || mapped == null) {
                _piUi.value = AgentUiState(
                    error = AiError(AiError.Kind.UNKNOWN, "This provider is not supported by the Pi engine yet."),
                )
                return@launch
            }
            val prepared = prepareAttachments(uris)
            if (prepared.error != null) {
                _attachmentError.value = prepared.error
                return@launch
            }
            val persisted = runCatching {
                graph.chat.upsert(
                    ChatMessage(
                        id = UUID.randomUUID().toString(),
                        projectId = id,
                        role = MessageRole.USER,
                        content = trimmed,
                        attachments = prepared.metadata,
                    ),
                )
            }
            if (persisted.isFailure && persisted.exceptionOrNull() !is kotlinx.coroutines.CancellationException) {
                _piUi.value = AgentUiState(
                    error = AiError(AiError.Kind.UNKNOWN, "Your message could not be saved."),
                )
                return@launch
            }
            val piImages = prepared.payloads
                .filter { it.isImage && !it.base64.isNullOrBlank() }
                .map { PiEngine.ImageAttachment(data = it.base64!!, mimeType = it.mimeType) }
            val attachNote = buildString {
                val textPayloads = prepared.payloads.filter { !it.isImage && !it.text.isNullOrBlank() }
                var budget = 80_000
                for (p in textPayloads) {
                    if (budget <= 0) break
                    val full = p.text!!
                    val chunk = full.take(minOf(40_000, budget))
                    append("\n\n[Attachment: ").append(p.name).append("]\n").append(chunk)
                    if (full.length > chunk.length) {
                        append("\n…[inline excerpt truncated]")
                    }
                    budget -= chunk.length
                }
            }
            val appSettingsForTools = runCatching { graph.settings.settings.first() }.getOrNull()
            val (hostExecutor, toolsConfig, _) =
                com.anvex.core.android.runtime.pi.PiHostToolExecutor.forAppGraph(
                    graph = graph,
                    projectId = null,
                    appSettings = appSettingsForTools,
                    isDirectChat = true,
                    onStatus = { status ->
                        _piUi.value = _piUi.value.copy(statusLine = status)
                    },
                )
            val systemPrompt = buildDirectSystemPrompt(hostExecutor, toolsConfig)
            _piUi.value = AgentUiState(streaming = true, statusLine = "Thinking…")
            val snapFlow = MutableStateFlow<com.anvex.core.android.runtime.pi.PiChatBridge.Snapshot?>(null)
            val snapCollector = launch {
                snapFlow.collect { snap ->
                    if (snap != null) {
                        _piUi.value = AgentUiState(
                            streaming = true,
                            streamText = snap.streamText,
                            streamReasoning = snap.streamReasoning,
                            statusLine = snap.statusLine,
                        )
                        delay(80L)
                    }
                }
            }
            try {
                val outcome = graph.piChatBridge.runTurn(
                    chatKey = id,
                    projectRoot = conversationDir(id),
                    prompt = trimmed + attachNote,
                    providerName = mapped.providerName,
                    modelId = mapped.modelId,
                    thinkingLevel = thinking,
                    apiKey = runtime.apiKey,
                    modelsJson = mapped.modelsJson,
                    images = piImages,
                    systemPrompt = systemPrompt,
                    noTools = !toolsConfig.anyEnabled,
                    noBuiltinTools = toolsConfig.anyEnabled,
                    anvexTools = toolsConfig.takeIf { it.anyEnabled },
                    hostToolHandler = hostExecutor,
                    approvalPrompt = PiEngine.ApprovalPrompt { false },
                    onSnapshot = { snap -> snapFlow.value = snap },
                )
                snapCollector.cancel()
                val memoryNote = hostExecutor.memoryNote()
                val pricedUsage = outcome.usage?.let { u ->
                    val inputPrice = provider.inputPricePerMillion
                    val outputPrice = provider.outputPricePerMillion
                    if (inputPrice == null && outputPrice == null) u
                    else u.copy(
                        costUsd = (u.promptTokens * (inputPrice ?: 0.0) + u.completionTokens * (outputPrice ?: 0.0)) / 1_000_000.0,
                    )
                }
                val reasoningText = outcome.reasoning.takeIf { it.isNotBlank() }?.take(20_000)
                if (outcome.success) {
                    if (outcome.finalText.isNotBlank()) {
                        graph.chat.upsert(
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                projectId = id,
                                role = MessageRole.ASSISTANT,
                                content = outcome.finalText,
                                model = mapped.modelId,
                                providerId = provider.id,
                                usage = pricedUsage,
                                thinkingLevel = thinking.name,
                                reasoning = reasoningText,
                            ),
                        )
                    }
                    _piUi.value = AgentUiState(memoryNote = memoryNote)
                } else {
                    val errText = outcome.error ?: "Pi run failed."
                    if (outcome.finalText.isNotBlank()) {
                        graph.chat.upsert(
                            ChatMessage(
                                id = UUID.randomUUID().toString(),
                                projectId = id,
                                role = MessageRole.ASSISTANT,
                                content = outcome.finalText + "\n\n[Stopped early: $errText]",
                                model = mapped.modelId,
                                providerId = provider.id,
                                usage = pricedUsage,
                                thinkingLevel = thinking.name,
                                reasoning = reasoningText,
                            ),
                        )
                    }
                    _piUi.value = AgentUiState(
                        error = AiError(AiError.Kind.UNKNOWN, errText),
                        engineError = outcome.error,
                        memoryNote = memoryNote,
                    )
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _piUi.value = AgentUiState(
                    error = AiError(AiError.Kind.UNKNOWN, "Chat failed: ${e.message ?: e.javaClass.simpleName}"),
                )
            } finally {
                if (_piUi.value.streaming) {
                    _piUi.value = _piUi.value.copy(streaming = false, streamText = "", streamReasoning = "", statusLine = null)
                }
            }
        }
    }

    private suspend fun buildDirectSystemPrompt(
        hostExecutor: com.anvex.core.android.runtime.pi.PiHostToolExecutor,
        toolsConfig: PiEngine.AnvexToolsConfig,
    ): String = buildString {
        append(
            "You are Anvex, a helpful AI assistant running inside the Anvex Android app. " +
                if (toolsConfig.anyEnabled) {
                    "This is a direct conversation with no project workspace or file/shell tools attached. "
                } else {
                    "This is a direct conversation with no project workspace or tools attached. "
                } +
                "Answer directly in concise Markdown. Reply in the language of the user's latest message " +
                "(Persian in, Persian out). Keep code, identifiers, and file names in English.",
        )
        val appSettings = runCatching { graph.settings.settings.first() }.getOrNull()
        if (appSettings?.memoryEnabled == true) {
            val memBlock = runCatching { graph.memory.promptBlock() }.getOrDefault("")
            if (memBlock.isNotBlank()) {
                append("\n\n<user_memory>\n").append(memBlock).append("\n</user_memory>")
            }
        }
        val customInstr = appSettings?.customInstructions.orEmpty()
        if (customInstr.isNotBlank()) {
            append("\n\n<user_instructions>\n").append(customInstr.trim().take(4_000)).append("\n</user_instructions>")
        }
        val toolGuidance = hostExecutor.promptGuidance()
        if (toolGuidance.isNotBlank()) {
            append("\n\n<anvex_tools>\n").append(toolGuidance).append("\n</anvex_tools>")
        }
    }

    fun cancel() {
        piJob?.cancel()
    }

    /**
     * True retry (audit 2026-11-03): resends the last user turn WITH its
     * original attachments and drops the failed turn's persisted error
     * stub first.
     */
    fun retryLast() {
        if (sessionState.value.streaming) return
        val lastUser = messages.value.lastOrNull { it.role == MessageRole.USER } ?: return
        viewModelScope.launch {
            val id = _activeId.value ?: return@launch
            val history = graph.chat.observeRecentForProject(id).first()
            history.filter { it.createdAt > lastUser.createdAt && it.role == MessageRole.ASSISTANT && it.error != null }
                .forEach { runCatching { graph.chat.delete(it.id) } }
            val uris = lastUser.attachments.mapNotNull { runCatching { Uri.parse(it.uri) }.getOrNull() }
            send(lastUser.content, uris)
        }
    }

    /** Clear every error surface this VM owns (session + attachment + build). */
    fun clearError() {
        _piUi.value = _piUi.value.copy(error = null, engineError = null)
        _attachmentError.value = null
        _sessionError.value = null
    }

    /**
     * v4.4.6: "create project from conversation" handoff. Creates a blank
     * project and hands the (capped) transcript to the project's Agent tab
     * through the existing [NewProjectHandoff] mechanism.
     */
    private val _creatingProject = MutableStateFlow(false)

    fun createProjectFromActive(title: String, onOpen: (projectId: String) -> Unit) {
        if (_creatingProject.value) return
        val id = _activeId.value ?: return
        _creatingProject.value = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
            val transcript = runCatching {
                graph.chat.observeForProject(id).first()
            }.getOrDefault(emptyList())
            val handoff = buildHandoffPrompt(title, transcript)
            when (val result = graph.projects.create(
                name = title.trim().take(60).ifBlank { "From chat" },
                type = com.anvex.core.model.ProjectType.UNKNOWN,
                description = "Created from a direct-chat conversation.",
            )) {
                is com.anvex.core.android.repo.RepoResult.Ok -> {
                    com.anvex.app.ui.screens.home.NewProjectHandoff.pendingPrompt = handoff
                    graph.settings.setLastProject(result.value.id)
                    withContext(Dispatchers.Main) { onOpen(result.value.id) }
                }
                is com.anvex.core.android.repo.RepoResult.Err -> {
                    // Surface via the attachment error banner — a generic notice channel.
                    withContext(Dispatchers.Main) {
                        _attachmentError.value = "${result.title}: ${result.detail}"
                    }
                }
            }
            } finally {
                _creatingProject.value = false
            }
        }
    }

    private fun buildHandoffPrompt(title: String, transcript: List<ChatMessage>): String = buildString {
        append("The user discussed the following with me in a direct chat")
            .append(" (no project). Continue helping with it in this project.\n\n")
        append("--- conversation: ").append(title.trim().take(80)).append(" ---\n")
        var used = length
        for (msg in transcript) {
            if (used >= 6_000) {
                append("\n[earlier messages trimmed]\n")
                break
            }
            val who = if (msg.role == com.anvex.core.model.MessageRole.USER) "User" else "Assistant"
            val line = "$who: ${msg.content.trim().take(1_500)}\n\n"
            append(line)
            used += line.length
        }
    }

    // ---- attachments (adapted from ChatViewModel; persists into the
    // conversation's app-private sandbox instead of a project workspace) ----

    private suspend fun prepareAttachments(uris: List<Uri>): PreparedAttachments = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext PreparedAttachments(emptyList(), emptyList())
        val id = _activeId.value ?: return@withContext PreparedAttachments(emptyList(), emptyList(), "No active conversation.")
        val fs = RealProjectFileSystem(conversationDir(id))
        val resolver = graph.context.contentResolver
        val payloads = ArrayList<com.anvex.core.ai.ChatAttachment>()
        val metadata = ArrayList<AttachmentMeta>()
        val uniqueUris = uris.distinct().take(MAX_ATTACHMENTS)
        var totalBytes = 0L

        for (uri in uniqueUris) {
            val mime = resolver.getType(uri)?.lowercase() ?: "application/octet-stream"
            val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
            val safeName = sanitizeAttachmentName(name)
            val size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0L) } ?: 0L
            val image = mime.startsWith("image/")
            val isPdf = mime == "application/pdf" || name.lowercase().endsWith(".pdf")
            val max = if (image) MAX_IMAGE_BYTES else MAX_FILE_BYTES
            if (size > max) {
                return@withContext PreparedAttachments(emptyList(), emptyList(),
                    "$name is too large. Maximum is ${max / (1024 * 1024)} MB.")
            }
            if (totalBytes + size > MAX_TOTAL_ATTACHMENT_BYTES) {
                return@withContext PreparedAttachments(emptyList(), emptyList(),
                    "Attachments are too large together. Maximum total is ${MAX_TOTAL_ATTACHMENT_BYTES / (1024 * 1024)} MB.")
            }
            val bytes = resolver.openInputStream(uri)?.use { input -> readBounded(input, max) }
                ?: return@withContext PreparedAttachments(emptyList(), emptyList(), "Cannot read $name")
            if (bytes.size.toLong() > max) {
                return@withContext PreparedAttachments(emptyList(), emptyList(),
                    "$name is too large. Maximum is ${max / (1024 * 1024)} MB.")
            }
            totalBytes += bytes.size

            val metadataItem = AttachmentMeta(
                UUID.randomUUID().toString(), uri.toString(), name, mime, size,
                if (image) AttachmentKind.IMAGE else AttachmentKind.FILE
            )

            when {
                isPdf -> {
                    val pages = runCatching {
                        com.anvex.core.android.pdf.PdfPageRenderer.render(
                            graph.context, bytes, MAX_PDF_PAGES, MAX_PDF_PAGE_WIDTH_PX)
                    }.getOrDefault(emptyList())
                    if (pages.isEmpty()) {
                        return@withContext PreparedAttachments(emptyList(), emptyList(),
                            "Could not read pages from $name. The file may be encrypted or damaged.")
                    }
                    pages.forEachIndexed { index, jpeg ->
                        payloads += com.anvex.core.ai.ChatAttachment(
                            "$name (page ${index + 1})", "image/jpeg",
                            Base64.encodeToString(jpeg, Base64.NO_WRAP), null, true)
                    }
                }
                image -> {
                    payloads += com.anvex.core.ai.ChatAttachment(
                        name, mime, Base64.encodeToString(bytes, Base64.NO_WRAP), null, true)
                }
                mime.startsWith("text/") || isTextExtension(name) || looksLikeUtf8Text(bytes) -> {
                    val text = bytes.toString(Charsets.UTF_8)
                    payloads += com.anvex.core.ai.ChatAttachment(
                        name, mime, text = text.take(MAX_TEXT_CHARS), isImage = false)
                }
                isZip(name, mime) -> {
                    val storedPath = persistAttachment(fs, safeName, bytes)
                        ?: return@withContext PreparedAttachments(emptyList(), emptyList(),
                            "Cannot save $name to the attachment store.")
                    val inspection = inspectZip(bytes)
                    payloads += com.anvex.core.ai.ChatAttachment(
                        name = name,
                        mimeType = mime,
                        text = buildString {
                            append("The user attached a binary ZIP archive named ").append(name).append(".\n")
                            append("The original archive was saved in the chat attachment store at: ").append(storedPath).append("\n")
                            append(inspection)
                        }.take(MAX_ATTACHMENT_CONTEXT_CHARS),
                        isImage = false,
                    )
                }
                else -> {
                    val storedPath = persistAttachment(fs, safeName, bytes)
                        ?: return@withContext PreparedAttachments(emptyList(), emptyList(),
                            "Cannot save $name to the attachment store.")
                    payloads += com.anvex.core.ai.ChatAttachment(
                        name = name,
                        mimeType = mime,
                        text = "The user attached a binary file named $name (${mime}, ${size} bytes). " +
                            "It was saved in the chat attachment store at $storedPath. " +
                            "The provider cannot inspect its binary bytes directly; do not claim to have read them.",
                        isImage = false,
                    )
                }
            }
            metadata += metadataItem
        }
        PreparedAttachments(payloads, metadata)
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes.toInt(), 64 * 1024))
        val buffer = ByteArray(64 * 1024)
        while (out.size() <= maxBytes) {
            val n = input.read(buffer)
            if (n < 0) break
            if (out.size() + n > maxBytes) {
                out.write(buffer, 0, (maxBytes - out.size()).toInt())
                break
            }
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    private fun persistAttachment(fs: RealProjectFileSystem, safeName: String, bytes: ByteArray): String? {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }.take(16)
        val path = "attachments/$digest-$safeName"
        return runCatching {
            fs.mkdirs("attachments")
            if (!fs.exists(path)) fs.writeFileBytes(path, bytes)
            path
        }.getOrNull()
    }

    private fun sanitizeAttachmentName(name: String): String {
        val cleaned = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_', '-')
        return cleaned.take(120).ifBlank { "attachment.bin" }
    }

    private fun isTextExtension(name: String): Boolean {
        val baseName = name.substringAfterLast('/').substringAfterLast('\\')
        if (baseName in EXACT_TEXT_FILENAMES) return true
        val ext = baseName.substringAfterLast('.', "").lowercase()
        return ext in TEXT_EXTENSIONS
    }

    private fun looksLikeUtf8Text(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val sampleLen = minOf(bytes.size, 8_192)
        for (i in 0 until sampleLen) {
            if (bytes[i] == 0.toByte()) return false
        }
        val decoded = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes, 0, sampleLen))
        } catch (_: Exception) {
            return false
        }
        if (decoded.isEmpty()) return false
        var printable = 0
        for (i in 0 until decoded.length) {
            val c = decoded[i]
            if (c.isWhitespace() || !c.isISOControl()) printable++
        }
        return printable * 100 >= decoded.length * 85
    }

    private fun isZip(name: String, mime: String): Boolean =
        mime == "application/zip" || mime == "application/x-zip-compressed" ||
            name.substringAfterLast('.', "").equals("zip", ignoreCase = true)

    private fun inspectZip(bytes: ByteArray): String {
        val maxEntries = 200
        val maxExtractedBytes = 2L * 1024 * 1024
        val maxSnippetChars = 80_000
        var entries = 0
        var extracted = 0L
        val textExtensions = setOf(
            "txt", "md", "markdown", "json", "xml", "csv", "html", "htm", "css",
            "js", "mjs", "cjs", "ts", "tsx", "jsx", "kt", "java", "py", "rb",
            "go", "rs", "yaml", "yml", "toml", "gradle", "kts", "properties"
        )
        return try {
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes)).use { zip ->
                val sb = StringBuilder("ZIP contents (bounded inspection):\n")
                var entry = zip.nextEntry
                while (entry != null && entries < maxEntries && extracted < maxExtractedBytes) {
                    entries++
                    val raw = entry.name
                    val safe = runCatching { PathSanitizer.sanitize(raw) }.getOrNull()
                    if (safe == null) {
                        sb.append("- [blocked unsafe path] ").append(raw.take(180)).append('\n')
                    } else if (entry.isDirectory) {
                        sb.append("- ").append(safe).append("/\n")
                    } else {
                        sb.append("- ").append(safe).append('\n')
                        val ext = safe.substringAfterLast('.', "").lowercase()
                        if (ext in textExtensions) {
                            val remaining = (maxExtractedBytes - extracted).coerceAtMost(512 * 1024L).toInt()
                            val data = readBounded(zip, remaining.toLong())
                            extracted += data.size
                            val text = data.toString(Charsets.UTF_8)
                            if (sb.length < maxSnippetChars && text.isNotBlank()) {
                                sb.append("### ").append(safe).append('\n')
                                sb.append(text.take((maxSnippetChars - sb.length).coerceAtLeast(0))).append("\n\n")
                            }
                        }
                    }
                    entry = zip.nextEntry
                }
                if (entry != null) {
                    sb.append("...[inspection limit reached — the archive contains more entries than are listed here; absence from this list is not evidence of absence from the archive]\n")
                }
                sb.append("\n$entries entries listed.\n")
                sb.toString().take(MAX_ATTACHMENT_CONTEXT_CHARS)
            }
        } catch (_: Exception) {
            "Could not inspect the ZIP archive.\n"
        }
    }
}
