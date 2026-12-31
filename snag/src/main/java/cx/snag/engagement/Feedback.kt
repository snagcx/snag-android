package cx.snag

import cx.snag.internal.Log
import cx.snag.internal.SnagCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

// In-app feedback (backend docs/FEEDBACK.md): ideas users vote on, known issues, and private problem reports.
// Decoding is lenient: unknown fields are ignored and unknown statuses are kept as raw strings.

/** An idea (`kind` = `idea`) or a known issue (`kind` = `issue`). */
internal data class FeedbackItem(
    val id: String,
    val kind: String,
    val title: String,
    val body: String,
    /** Ideas: `pending`, `open`, `planned`, `in_progress`, `shipped`. Issues: `investigating`, `fix_coming`. */
    val status: String,
    /** A short text from the team, shown beside the status. */
    val note: String,
    /** Null on ideas when the app hides vote counts. */
    val votes: Int?,
    val voted: Boolean,
    val mine: Boolean,
    val createdAt: Instant,
) {
    /** The user's own idea that the team hasn't reviewed yet: only they see it. */
    val isPending: Boolean get() = status == "pending"

    companion object {
        fun from(o: JsonObject): FeedbackItem? {
            val id = o.nonEmpty("id") ?: return null
            return FeedbackItem(
                id = id, kind = o.nonEmpty("kind") ?: "idea", title = o.strOrEmpty("title"), body = o.strOrEmpty("body"),
                status = o.strOrEmpty("status"), note = o.strOrEmpty("note"), votes = o.int("votes"),
                voted = o.bool("voted") ?: false, mine = o.bool("mine") ?: false,
                createdAt = o.instant("created_at") ?: Instant.EPOCH,
            )
        }
    }
}

/** `GET /v1/sdk/feedback`. */
internal data class FeedbackBoard(
    val enabled: Boolean,
    val showVotes: Boolean,
    /** Most-voted first, as the server sent them. */
    val ideas: List<FeedbackItem>,
    val issues: List<FeedbackItem>,
) {
    fun find(id: String): FeedbackItem? = ideas.firstOrNull { it.id == id } ?: issues.firstOrNull { it.id == id }

    fun replacing(id: String, change: (FeedbackItem) -> FeedbackItem): FeedbackBoard = copy(
        ideas = ideas.map { if (it.id == id) change(it) else it }, issues = issues.map { if (it.id == id) change(it) else it },
    )

    companion object {
        val OFF = FeedbackBoard(false, true, emptyList(), emptyList())

        fun from(o: JsonObject): FeedbackBoard {
            if (o.bool("enabled") != true) return OFF
            fun list(key: String) = o.arrAt(key)?.mapNotNull { it.obj()?.let(FeedbackItem::from) } ?: emptyList()
            // Declined ideas and fixed issues are hidden by the server; left out here too in case one slips through.
            return FeedbackBoard(true, o.bool("show_votes") ?: true, list("ideas").filter { it.status != "declined" },
                list("issues").filter { it.status != "fixed" })
        }
    }
}

/** The answer to a vote or unvote. */
internal data class FeedbackVote(val id: String, val votes: Int?, val voted: Boolean)

/** What is sent with a problem report. Empty values are left out. */
internal data class FeedbackContext(val appVersion: String, val os: String, val device: String, val screen: String, val locale: String) {
    fun json(): JsonObject = buildJsonObject {
        if (appVersion.isNotEmpty()) put("app_version", appVersion)
        if (os.isNotEmpty()) put("os", os)
        if (device.isNotEmpty()) put("device", device)
        if (screen.isNotEmpty()) put("screen", screen)
        if (locale.isNotEmpty()) put("locale", locale)
    }

    /** The lines of the "Sent with your report" box. */
    fun lines(): List<Pair<String, String>> = listOf("App version" to appVersion, "OS" to os, "Device" to device, "Screen" to screen)
        .filter { it.second.isNotEmpty() }

    companion object {
        /** [device]: what the session sends about the device (`model`, `os_version`, `locale`). */
        fun from(appVersion: String, device: JsonObject, screen: String = "") = FeedbackContext(
            appVersion = appVersion.ifEmpty { device.strOrEmpty("app_version") }, os = device.strOrEmpty("os_version"),
            device = device.strOrEmpty("model"), screen = screen, locale = device.strOrEmpty("locale"),
        )
    }
}

internal enum class FeedbackFilter(val label: String) {
    TOP("Top"), NEW("New"), PLANNED("Planned"), IN_PROGRESS("In progress"), SHIPPED("Shipped"), MY_VOTES("My votes"),
}

/** What the Feedback screen shows from a board: pure functions. */
internal object FeedbackLogic {
    const val TITLE_MIN = 5
    const val TITLE_MAX = 140
    const val DETAILS_MAX = 2000
    const val REPORT_MIN = 10
    const val REPORT_MAX = 4000

    /**
     * The ideas for a chip, narrowed by the search text. Top: not shipped, most votes first. New: newest first.
     * The others keep the server's order (most votes first).
     */
    fun ideas(all: List<FeedbackItem>, filter: FeedbackFilter, query: String = ""): List<FeedbackItem> {
        val q = query.trim().lowercase()
        val matching = if (q.isEmpty()) all else all.filter { q in it.title.lowercase() || q in it.body.lowercase() }
        return when (filter) {
            // Stable: with hidden counts (all null) the server's order is kept.
            // The user's own ideas still waiting for review come first, so they can see theirs was received.
            FeedbackFilter.TOP -> matching.filter { it.status != "shipped" }
                .sortedWith(compareByDescending<FeedbackItem> { it.isPending }.thenByDescending { it.votes ?: 0 })
            FeedbackFilter.NEW -> matching.sortedByDescending { it.createdAt }
            FeedbackFilter.PLANNED -> matching.filter { it.status == "planned" }
            FeedbackFilter.IN_PROGRESS -> matching.filter { it.status == "in_progress" }
            FeedbackFilter.SHIPPED -> matching.filter { it.status == "shipped" }
            FeedbackFilter.MY_VOTES -> matching.filter { it.voted }
        }
    }

    /** The words of 4 or more letters in a title, lowercased. */
    fun words(title: String): Set<String> =
        title.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 4 }.toSet()

    /** Up to [limit] ideas whose title shares a word of 4+ letters with [title]; most shared words first. */
    fun similar(title: String, ideas: List<FeedbackItem>, limit: Int = 3): List<FeedbackItem> {
        val typed = words(title)
        if (typed.isEmpty()) return emptyList()
        return ideas.map { it to words(it.title).count { w -> w in typed } }.filter { it.second > 0 }
            .sortedByDescending { it.second }.take(limit).map { it.first }
    }

    /** The tag beside a title, or null for none (an open idea, a status this version doesn't know). */
    fun statusLabel(item: FeedbackItem): String? = when (item.status) {
        "pending" -> "Waiting for review"
        "planned" -> "Planned"
        "in_progress" -> "In progress"
        "shipped" -> "Shipped"
        "investigating" -> "Investigating"
        "fix_coming" -> "Fix coming"
        else -> null
    }

    fun affected(votes: Int?): String = (votes ?: 0).let { if (it == 1) "1 person affected" else "$it people affected" }

    fun titleOk(title: String): Boolean = title.trim().length in TITLE_MIN..TITLE_MAX
    fun reportOk(body: String): Boolean = body.trim().length in REPORT_MIN..REPORT_MAX
}

/** The SDK side of docs/FEEDBACK.md: the board, ideas, votes and problem reports. */
internal class FeedbackManager(private val core: SnagCore, private val deviceInfo: () -> JsonObject) {
    private class Enabled(val value: Boolean, val at: Long)
    /** Whether the app has feedback on, from the last board fetched. In memory only. */
    @Volatile private var enabled: Enabled? = null
    /** A board fetched by [present] for the screen it is about to open, with the identity it was fetched for. */
    @Volatile private var fetched: Pair<Int, FeedbackBoard>? = null
    private val presenting = AtomicBoolean(false)

    companion object {
        /** The messenger home asks again after this long, so a switch in the dashboard shows up without a relaunch. */
        const val ENABLED_TTL_MS = 10 * 60_000L

        fun ideaBody(title: String, details: String): JsonObject = buildJsonObject {
            put("title", title.trim())
            details.trim().takeIf { it.isNotEmpty() }?.let { put("body", it) }
        }

        fun problemBody(body: String, attachmentIds: List<String>, clientId: String, context: FeedbackContext): JsonObject = buildJsonObject {
            put("body", body.trim())
            put("attachment_ids", JsonArray(attachmentIds.map { JsonPrimitive(it) }))
            put("client_id", clientId)
            put("context", context.json())
        }
    }

    /** [generation]: the identity the request is for (see ApiClient.request). Feedback being off is a board, not an error. */
    suspend fun board(generation: Int? = null): FeedbackBoard {
        val board = try {
            FeedbackBoard.from(core.api.request("GET", "sdk/feedback", generation = generation)?.obj() ?: throw SnagError.Decoding("Empty feedback board"))
        } catch (e: SnagError.Api) {
            if (e.code == "feedback_off" || e.code == "sdk_disabled") FeedbackBoard.OFF else throw e
        }
        enabled = Enabled(board.enabled, core.api.clock())
        return board
    }

    /** For the messenger home: answered from memory when known, else one fetch. False when it can't be fetched. */
    suspend fun isEnabled(): Boolean {
        enabled?.takeIf { core.api.clock() - it.at < ENABLED_TTL_MS }?.let { return it.value }
        return try { board().enabled } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.d { "Couldn't check whether feedback is on: ${e.message}" }
            enabled?.value ?: false
        }
    }

    suspend fun submitIdea(title: String, details: String, generation: Int? = null): FeedbackItem =
        core.api.request("POST", "sdk/feedback/ideas", ideaBody(title, details), generation = generation)?.obj()?.let(FeedbackItem::from)
            ?: throw SnagError.Decoding("Empty idea response")

    /** Vote ([on]) or take the vote back. Also "I have this too" on a known issue. Idempotent on the server. */
    suspend fun vote(id: String, on: Boolean, generation: Int? = null): FeedbackVote {
        val o = core.api.request(if (on) "POST" else "DELETE", "sdk/feedback/${id.pathSegment()}/vote", generation = generation)?.obj()
            ?: throw SnagError.Decoding("Empty vote response")
        return FeedbackVote(o.nonEmpty("id") ?: id, o.int("votes"), o.bool("voted") ?: on)
    }

    /** The same upload chat uses; returns the attachment id. */
    suspend fun upload(attachment: DraftAttachment, generation: Int? = null): String =
        core.api.upload("sdk/attachments", attachment.data, attachment.filename, attachment.mimeType, generation = generation)
            ?.obj()?.nonEmpty("id") ?: throw SnagError.Decoding("Upload failed")

    /** Returns the id of the conversation the report became. The same [clientId] gives the same conversation. */
    suspend fun reportProblem(body: String, attachmentIds: List<String>, clientId: String, context: FeedbackContext, generation: Int? = null): String =
        core.api.request("POST", "sdk/feedback/problems", problemBody(body, attachmentIds, clientId, context), generation = generation)
            ?.obj()?.nonEmpty("conversation_id") ?: throw SnagError.Decoding("Empty report response")

    fun context(screen: String = ""): FeedbackContext =
        FeedbackContext.from(core.appVersion, runCatching { deviceInfo() }.getOrDefault(JsonObject(emptyMap())), screen)

    /**
     * `Snag.presentFeedback`: fetches the board and calls [show] (on the main thread) when feedback is on. Off: logs
     * and does nothing. When the board can't be fetched, the screen opens only if feedback was on the last time it
     * was (the screen then offers to try again).
     */
    fun present(show: () -> Unit) {
        if (!presenting.compareAndSet(false, true)) return // asked for twice in a row
        core.scope.launch {
            try {
                val g = core.session.generation
                val on = try {
                    board(g).also { if (it.enabled) fetched = g to it }.enabled
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    if (enabled?.value != true) { Log.w { "Couldn't load feedback, so it wasn't shown: ${e.message}" }; return@launch }
                    true
                }
                if (!on) { Log.i { "Feedback is off for this app (Snag dashboard); presentFeedback did nothing" }; return@launch }
                core.main(show)
            } finally { presenting.set(false) }
        }
    }

    /** The board [present] fetched for this identity, once. */
    fun takeFetched(generation: Int): FeedbackBoard? {
        val f = fetched ?: return null
        fetched = null
        return f.second.takeIf { f.first == generation }
    }
}
