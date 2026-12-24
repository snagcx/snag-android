package cx.snag

import cx.snag.internal.SnagCore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/** The user's conversations, for the messenger home or a custom UI. */
class MessengerStore internal constructor(private val core: SnagCore) {
    data class State(
        val conversations: List<SnagConversation> = emptyList(),
        val settings: SnagRemoteSettings = SnagRemoteSettings.EMPTY,
        val user: SnagUser? = null,
        val isLoading: Boolean = false,
        val error: String? = null,
        val isConnected: Boolean = false,
    )

    private val _state = MutableStateFlow(State(settings = core.session.settings, user = core.session.user, isLoading = true))
    val state: StateFlow<State> = _state.asStateFlow()

    companion object {
        /** Null before Snag.configure. */
        fun make(): MessengerStore? = Snag.core?.let { MessengerStore(it) }
    }

    private val jobs = mutableListOf<kotlinx.coroutines.Job>()
    @Volatile private var shownGeneration = core.session.generation

    init {
        jobs += core.scope.launch {
            core.realtime.events.collect { e ->
                when (e) {
                    is SnagRealtimeEvent.Connected -> _state.update { it.copy(isConnected = true) }
                    is SnagRealtimeEvent.Ready -> refresh()
                    is SnagRealtimeEvent.Disconnected -> _state.update { it.copy(isConnected = false) }
                    is SnagRealtimeEvent.ConversationUpdated -> _state.update { s ->
                        val list = (s.conversations.filter { it.id != e.conversation.id } + e.conversation).sortedByDescending { it.sortDate }
                        s.copy(conversations = list)
                    }
                    else -> Unit
                }
            }
        }
        jobs += core.scope.launch {
            core.sessionChanges.collect {
                // Another user (or a logout): never show the previous user's conversations, even while loading.
                if (core.session.generation != shownGeneration) {
                    shownGeneration = core.session.generation
                    _state.value = State(settings = core.session.settings, user = core.session.user, isLoading = true)
                }
                refresh()
            }
        }
    }

    /** Stop listening for updates (call when the screen using this store goes away). */
    fun close() = jobs.forEach { it.cancel() }

    fun refresh() {
        core.scope.launch {
            if (_state.value.conversations.isEmpty()) _state.update { it.copy(isLoading = true) }
            val g = core.session.generation
            try {
                val list = core.listConversations()
                if (g != core.session.generation) return@launch // fetched for a user who has since signed out
                core.setUnread(list.sumOf { it.unreadCount })
                _state.update {
                    it.copy(conversations = list.sortedByDescending { c -> c.sortDate }, settings = core.session.settings,
                        user = core.session.user, isLoading = false, error = null, isConnected = core.realtime.isConnected)
                }
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e.message ?: "Couldn't load conversations") }
            }
        }
    }

    fun conversationStore(conversationId: String?): ConversationStore = ConversationStore(core, conversationId)

    /** Save the user's email (messenger email gate), then refresh. */
    fun saveEmail(email: String, onDone: (Result<Unit>) -> Unit = {}) {
        core.scope.launch {
            val r = runCatching { core.session.setTraits(SnagTraits(email = email)); Unit }
            refresh()
            core.main { onDone(r) }
        }
    }

    internal fun raw(): JsonObject = _state.value.settings.raw
}
