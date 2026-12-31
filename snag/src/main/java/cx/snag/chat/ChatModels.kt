package cx.snag

import kotlinx.serialization.json.JsonObject
import java.time.Instant

data class SnagConversation(
    val id: String,
    val subject: String,
    val status: String,
    val lastMessageAt: Instant?,
    val lastMessagePreview: String,
    val lastMessageAuthor: String,
    val unreadCount: Int,
    val csatRating: Int?,
    val createdAt: Instant,
) {
    val sortDate: Instant get() = lastMessageAt ?: createdAt

    companion object {
        internal fun from(o: JsonObject) = SnagConversation(
            id = o.strOrEmpty("id"), subject = o.strOrEmpty("subject"),
            status = o.str("status")?.takeIf { it in setOf("open", "snoozed", "closed") } ?: "open",
            lastMessageAt = o.instant("last_message_at"), lastMessagePreview = o.strOrEmpty("last_message_preview"),
            lastMessageAuthor = o.strOrEmpty("last_message_author"), unreadCount = o.int("unread_count") ?: 0,
            csatRating = o.int("csat_rating"), createdAt = o.instant("created_at") ?: Instant.EPOCH,
        )
    }
}

enum class SnagAuthorType { USER, AGENT, AI, BOT, SYSTEM;
    companion object { fun of(s: String?) = entries.firstOrNull { it.name.equals(s, true) } ?: SYSTEM }
}

data class SnagAuthor(val type: SnagAuthorType, val id: String?, val name: String?, val avatarUrl: String?)

data class SnagAttachment(
    val id: String, val filename: String, val contentType: String, val size: Long, val width: Int?, val height: Int?,
    val url: String, val createdAt: Instant?,
) {
    val isImage: Boolean get() = contentType.startsWith("image/")
    companion object {
        internal fun from(o: JsonObject) = SnagAttachment(
            o.strOrEmpty("id"), o.strOrEmpty("filename"), o.strOrEmpty("content_type"), o.long("size") ?: 0,
            o.int("width"), o.int("height"), o.strOrEmpty("url"), o.instant("created_at"),
        )
    }
}

data class SnagSource(val id: String, val title: String)

data class SnagMessage(
    val id: String,
    val conversationId: String,
    val author: SnagAuthor,
    /** text, event, csat_request, card, offer, unknown */
    val kind: String,
    val body: String,
    val payload: JsonObject,
    val attachments: List<SnagAttachment>,
    val clientId: String,
    val readByAgentAt: Instant?,
    val createdAt: Instant,
) {
    /** AI answer citations (help articles). */
    val sources: List<SnagSource>
        get() = payload.arrAt("sources")?.mapNotNull { it.obj() }
            ?.filter { (it.str("type") ?: "article") == "article" }
            ?.map { SnagSource(it.strOrEmpty("id"), it.strOrEmpty("title")) } ?: emptyList()

    val offer: SnagOffer? get() = payload.objAt("offer")?.let { SnagOffer.from(it) }

    companion object {
        private val KINDS = setOf("text", "event", "csat_request", "card", "offer", "note")
        internal fun from(o: JsonObject): SnagMessage {
            val a = o.objAt("author") ?: JsonObject(emptyMap())
            return SnagMessage(
                id = o.strOrEmpty("id"), conversationId = o.strOrEmpty("conversation_id"),
                author = SnagAuthor(SnagAuthorType.of(a.str("type")), a.nonEmpty("id"), a.nonEmpty("name"), a.nonEmpty("avatar_url")),
                kind = o.str("kind")?.takeIf { it in KINDS } ?: "unknown", body = o.strOrEmpty("body"),
                payload = o.objAt("payload") ?: JsonObject(emptyMap()),
                attachments = o.arrAt("attachments")?.mapNotNull { it.obj()?.let(SnagAttachment::from) } ?: emptyList(),
                clientId = o.strOrEmpty("client_id"), readByAgentAt = o.instant("read_by_agent_at"),
                createdAt = o.instant("created_at") ?: Instant.now(),
            )
        }
    }
}

/** An image or file to send with a message. */
class DraftAttachment(val data: ByteArray, val filename: String, val mimeType: String)

data class PendingMessage(
    /** The client_id sent to the server. */
    val id: String,
    val body: String,
    val imageData: ByteArray?,
    val fileName: String?,
    val state: State,
    val createdAt: Instant,
) {
    sealed class State {
        data object Sending : State()
        data class Failed(val message: String) : State()
    }
    override fun equals(other: Any?) = other is PendingMessage && other.id == id && other.state == state && other.body == body
    override fun hashCode() = id.hashCode()
}

sealed class ChatItem {
    abstract val key: String
    data class Message(val message: SnagMessage) : ChatItem() { override val key get() = message.id }
    data class Pending(val pending: PendingMessage) : ChatItem() { override val key get() = "pending-" + pending.id }
}

sealed class SnagRealtimeEvent {
    data object Connected : SnagRealtimeEvent()
    data object Disconnected : SnagRealtimeEvent()
    data object Ready : SnagRealtimeEvent()
    data class MessageCreated(val message: SnagMessage) : SnagRealtimeEvent()
    data class ConversationUpdated(val conversation: SnagConversation) : SnagRealtimeEvent()
    data class ConversationRead(val conversationId: String, val at: Instant?) : SnagRealtimeEvent()
    data class Typing(val conversationId: String, val typing: Boolean, val name: String?) : SnagRealtimeEvent()
    data class InAppMessage(val raw: JsonObject) : SnagRealtimeEvent()

    companion object {
        /** Null for unknown types, and for frames without the ids they are about (nothing could act on them). */
        internal fun parse(type: String, d: JsonObject): SnagRealtimeEvent? = when (type) {
            "ready" -> Ready
            "message.created" ->
                if (d.nonEmpty("id") != null && d.nonEmpty("conversation_id") != null) MessageCreated(SnagMessage.from(d)) else null
            "conversation.updated" -> if (d.nonEmpty("id") != null) ConversationUpdated(SnagConversation.from(d)) else null
            "conversation.read" -> d.nonEmpty("conversation_id")?.let { ConversationRead(it, d.instant("at")) }
            "typing" -> d.nonEmpty("conversation_id")?.let { Typing(it, d.bool("typing") ?: false, d.objAt("author")?.nonEmpty("name")) }
            "inapp.message" -> InAppMessage(d)
            else -> null
        }
    }
}
