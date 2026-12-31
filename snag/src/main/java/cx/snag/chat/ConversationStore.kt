package cx.snag

import cx.snag.internal.SnagCore
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID

/** One conversation thread (or a new one when [conversationId] is null). */
class ConversationStore internal constructor(private val core: SnagCore, conversationId: String?) {
    data class State(
        val conversationId: String? = null,
        val conversation: SnagConversation? = null,
        val items: List<ChatItem> = emptyList(),
        val hasMore: Boolean = false,
        val isLoading: Boolean = false,
        val agentTyping: String? = null,
        val error: String? = null,
        val readByAgentAt: Instant? = null,
    ) {
        val isNew: Boolean get() = conversationId == null
    }

    private val _state = MutableStateFlow(State(conversationId = conversationId))
    val state: StateFlow<State> = _state.asStateFlow()
    private val _draft = MutableStateFlow("")
    val draft: StateFlow<String> = _draft.asStateFlow()

    private val messages = linkedMapOf<String, SnagMessage>()
    private val pending = mutableListOf<PendingMessage>()
    private val pendingAttachments = mutableMapOf<String, DraftAttachment>()
    private var visible = false
    private var typingSent = false
    private var typingStop: Job? = null
    private var typingClear: Job? = null

    private var listener: Job? = null
    private var sessionListener: Job? = null
    /** The identity this thread belongs to; after a logout or user switch it starts over as a new conversation. */
    @Volatile private var generation = core.session.generation
    /** Held while the first message creates the conversation, so a second quick message joins it. */
    private val createLock = kotlinx.coroutines.sync.Mutex()

    init {
        sessionListener = core.scope.launch {
            core.sessionChanges.collect { if (core.session.generation != generation) userChanged() }
        }
        listener = core.scope.launch {
            core.realtime.events.collect { e ->
                val id = _state.value.conversationId
                when (e) {
                    is SnagRealtimeEvent.Ready -> if (id != null) load()
                    is SnagRealtimeEvent.MessageCreated -> if (e.message.conversationId == id && id != null) {
                        merge(listOf(e.message))
                        if (e.message.author.type != SnagAuthorType.USER) _state.update { it.copy(agentTyping = null) }
                        if (visible) markRead()
                    }
                    is SnagRealtimeEvent.ConversationUpdated -> if (e.conversation.id == id) _state.update { it.copy(conversation = e.conversation) }
                    is SnagRealtimeEvent.ConversationRead -> if (e.conversationId == id) _state.update { it.copy(readByAgentAt = e.at ?: Instant.now()) }
                    is SnagRealtimeEvent.Typing -> if (e.conversationId == id) {
                        typingClear?.cancel()
                        _state.update { it.copy(agentTyping = if (e.typing) (e.name ?: "") else null) }
                        if (e.typing) typingClear = core.scope.launch { delay(8_000); _state.update { it.copy(agentTyping = null) } }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun userChanged() {
        generation = core.session.generation
        synchronized(messages) { messages.clear(); pending.clear(); pendingAttachments.clear() }
        typingStop?.cancel(); typingSent = false
        _state.value = State()
    }

    /** Stop listening for updates (call when the thread's screen goes away). */
    fun close() {
        if (core.visibleConversation === this) core.visibleConversation = null
        stopTyping()
        sessionListener?.cancel()
        listener?.cancel()
        typingClear?.cancel()
    }

    fun load() {
        val id = _state.value.conversationId ?: return
        val g = generation
        core.scope.launch {
            _state.update { it.copy(isLoading = messages.isEmpty()) }
            try {
                // coroutineScope keeps a failed request inside this try (a bare async would cancel the parent and escape it).
                val (c, m) = kotlinx.coroutines.coroutineScope {
                    val conv = async { core.api.request("GET", "sdk/conversations/${id.pathSegment()}") as? JsonObject }
                    val msgs = async { core.api.request("GET", "sdk/conversations/${id.pathSegment()}/messages?limit=50") as? JsonObject }
                    conv.await()?.let { SnagConversation.from(it) } to msgs.await()
                }
                if (g != generation) return@launch
                merge(m?.arrAt("data")?.mapNotNull { it.obj()?.let(SnagMessage::from) } ?: emptyList())
                _state.update { it.copy(conversation = c ?: it.conversation, hasMore = m?.bool("has_more") ?: false, isLoading = false, error = null) }
                if (visible) markRead()
            } catch (e: Exception) {
                _state.update { it.copy(isLoading = false, error = e.message) }
            }
        }
    }

    fun loadOlder() {
        val id = _state.value.conversationId ?: return
        if (!_state.value.hasMore) return
        val oldest = synchronized(messages) { messages.values.minWithOrNull(compareBy({ it.createdAt }, { it.id })) } ?: return
        val g = generation
        core.scope.launch {
            try {
                val m = core.api.request("GET", "sdk/conversations/${id.pathSegment()}/messages?limit=50&before=${oldest.id.queryValue()}") as? JsonObject
                if (g != generation) return@launch // the user changed: this page was the previous user's
                merge(m?.arrAt("data")?.mapNotNull { it.obj()?.let(SnagMessage::from) } ?: emptyList())
                _state.update { it.copy(hasMore = m?.bool("has_more") ?: false) }
            } catch (e: Exception) { if (g == generation) _state.update { it.copy(error = e.message) } }
        }
    }

    fun setVisible(isVisible: Boolean) {
        visible = isVisible
        if (isVisible) core.visibleConversation = this else if (core.visibleConversation === this) core.visibleConversation = null
        if (isVisible) markRead() else stopTyping()
    }

    fun setDraft(text: String) {
        _draft.value = text
        val id = _state.value.conversationId ?: return
        if (text.isEmpty()) { stopTyping(); return }
        if (!typingSent) typingSent = core.realtime.send("typing.start", buildJsonObject { put("conversation_id", id) })
        typingStop?.cancel()
        typingStop = core.scope.launch { delay(4_000); stopTyping() }
    }

    private fun stopTyping() {
        typingStop?.cancel()
        val id = _state.value.conversationId
        if (typingSent && id != null) core.realtime.send("typing.stop", buildJsonObject { put("conversation_id", id) })
        typingSent = false
    }

    /** Send the draft (and an optional attachment). */
    fun send(attachment: DraftAttachment? = null) {
        val body = _draft.value.trim()
        if (body.isEmpty() && attachment == null) return
        _draft.value = ""
        stopTyping()
        val p = PendingMessage(UUID.randomUUID().toString().lowercase(), body,
            attachment?.takeIf { it.mimeType.startsWith("image/") }?.data, attachment?.filename, PendingMessage.State.Sending, Instant.now())
        synchronized(messages) { pending.add(p); attachment?.let { pendingAttachments[p.id] = it } }
        publish()
        deliver(p)
    }

    fun retry(clientId: String) {
        val p = synchronized(messages) {
            val i = pending.indexOfFirst { it.id == clientId }.takeIf { it >= 0 } ?: return
            pending[i] = pending[i].copy(state = PendingMessage.State.Sending); pending[i]
        }
        publish()
        deliver(p)
    }

    fun discard(clientId: String) {
        synchronized(messages) { pending.removeAll { it.id == clientId }; pendingAttachments.remove(clientId) }
        publish()
    }

    fun rate(rating: Int, comment: String = "", onDone: (Result<Unit>) -> Unit = {}) {
        val id = _state.value.conversationId ?: return
        core.scope.launch {
            val r = runCatching {
                core.api.request("POST", "sdk/conversations/${id.pathSegment()}/csat", buildJsonObject { put("rating", rating); put("comment", comment) })
                _state.update { s -> s.copy(conversation = s.conversation?.copy(csatRating = rating)) }
                Unit
            }
            core.main { onDone(r) }
        }
    }

    private fun deliver(p: PendingMessage) {
        val g = generation
        core.scope.launch {
            try {
                val att = synchronized(messages) { pendingAttachments[p.id] }
                val ids = att?.let {
                    val up = core.api.upload("sdk/attachments", it.data, it.filename, it.mimeType, generation = g) as? JsonObject
                    listOf(up?.str("id") ?: error("Upload failed"))
                } ?: emptyList()
                val body = buildJsonObject {
                    put("body", p.body); put("client_id", p.id); put("attachment_ids", JsonArray(ids.map { JsonPrimitive(it) }))
                }
                // The first message creates the conversation; one sent meanwhile waits and joins it. Each request
                // is tied to the user who wrote the message: after a logout or switch it fails instead of posting
                // their text as the next user.
                createLock.lock()
                val existing = _state.value.conversationId
                if (existing != null) createLock.unlock()
                val msg = if (existing != null) {
                    (core.api.request("POST", "sdk/conversations/${existing.pathSegment()}/messages", body, generation = g) as? JsonObject)?.let(SnagMessage::from)
                } else try {
                    val res = core.api.request("POST", "sdk/conversations", body, generation = g) as? JsonObject
                    val conv = res?.let(SnagConversation::from)
                    if (conv != null && g == generation) _state.update { it.copy(conversationId = conv.id, conversation = conv) }
                    res?.objAt("message")?.let(SnagMessage::from)
                } finally { createLock.unlock() }
                if (g != generation) return@launch // the user changed: this thread was cleared
                synchronized(messages) { pendingAttachments.remove(p.id) }
                if (msg != null) merge(listOf(msg)) else discard(p.id)
            } catch (e: Exception) {
                synchronized(messages) {
                    val i = pending.indexOfFirst { it.id == p.id }
                    if (i >= 0) pending[i] = pending[i].copy(state = PendingMessage.State.Failed(e.message ?: "Not sent"))
                }
                publish()
            }
        }
    }

    private fun merge(list: List<SnagMessage>) {
        synchronized(messages) {
            list.forEach { messages[it.id] = it }
            val confirmed = messages.values.map { it.clientId }.filter { it.isNotEmpty() }.toSet()
            pending.removeAll { it.id in confirmed }
        }
        publish()
    }

    private fun publish() {
        val (items, readAt) = synchronized(messages) {
            val sorted = messages.values.sortedWith(compareBy({ it.createdAt }, { it.id }))
            (sorted.map { ChatItem.Message(it) } + pending.map { ChatItem.Pending(it) }) to sorted.mapNotNull { it.readByAgentAt }.maxOrNull()
        }
        _state.update { it.copy(items = items, readByAgentAt = readAt ?: it.readByAgentAt) }
    }

    private fun markRead() {
        val id = _state.value.conversationId ?: return
        val hasAgent = synchronized(messages) { messages.values.any { it.author.type != SnagAuthorType.USER } }
        if (!hasAgent) return
        core.scope.launch { runCatching { core.api.request("POST", "sdk/conversations/${id.pathSegment()}/read") } }
        _state.update { s -> s.copy(conversation = s.conversation?.copy(unreadCount = 0)) }
    }
}
