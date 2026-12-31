package cx.snag.ui

import cx.snag.DraftAttachment
import cx.snag.FeedbackBoard
import cx.snag.FeedbackContext
import cx.snag.FeedbackFilter
import cx.snag.FeedbackItem
import cx.snag.FeedbackLogic
import cx.snag.SnagError
import cx.snag.internal.SnagCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * The Feedback screen's state and actions (backend docs/FEEDBACK.md, "Screen the SDKs show"). No views here, so it
 * is tested without a device. Every request is made for the identity the board was loaded for: after a logout or
 * user switch the screen starts over and late answers for the previous user are dropped.
 */
internal class FeedbackModel(private val core: SnagCore, initial: FeedbackBoard? = null) {
    enum class Page { BOARD, SUGGEST, SUGGEST_SENT, REPORT, REPORT_SENT }
    enum class Tab(val label: String) { IDEAS("Ideas"), PROBLEMS("Problems") }

    data class State(
        val loading: Boolean = true,
        val loadError: String? = null,
        val board: FeedbackBoard? = null,
        val page: Page = Page.BOARD,
        val tab: Tab = Tab.IDEAS,
        val filter: FeedbackFilter = FeedbackFilter.TOP,
        val query: String = "",
        /** Items with a vote on its way to the server. */
        val voting: Set<String> = emptySet(),
        val voteError: String? = null,
        /** The title being typed in the suggest form, for "Already requested?". */
        val draftTitle: String = "",
        val sending: Boolean = false,
        val sendError: String? = null,
        /** Shown after an idea or a report was sent. */
        val sentMessage: String? = null,
    ) {
        val ideas: List<FeedbackItem> get() = FeedbackLogic.ideas(board?.ideas ?: emptyList(), filter, query)
        val issues: List<FeedbackItem> get() = board?.issues ?: emptyList()
        val showVotes: Boolean get() = board?.showVotes ?: true
        /** "Already requested? Vote instead". */
        val similar: List<FeedbackItem> get() = FeedbackLogic.similar(draftTitle, board?.ideas ?: emptyList())
    }

    private val _state = MutableStateFlow(State(loading = initial == null, board = initial))
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var generation = core.session.generation
    private val jobs = mutableListOf<Job>()

    /** A report that was tried: sent again unchanged, it reuses the same id (and upload) so it can't be filed twice. */
    private class Attempt(val body: String, val attachment: DraftAttachment?, val clientId: String, var attachmentId: String? = null)
    private var attempt: Attempt? = null

    init {
        jobs += core.scope.launch {
            core.sessionChanges.collect {
                // Another user (or a logout): never show the previous user's votes and pending ideas.
                if (core.session.generation != generation) {
                    generation = core.session.generation
                    attempt = null
                    _state.value = State()
                    load()
                }
            }
        }
        if (initial == null) load()
    }

    /** Stop listening for user changes (the screen is gone). */
    fun close() = jobs.forEach { it.cancel() }

    val context: FeedbackContext get() = core.feedback.context()

    fun load() {
        val g = generation
        _state.update { it.copy(loading = it.board == null, loadError = null) }
        core.scope.launch {
            try {
                val board = core.feedback.board(g)
                if (g == generation) _state.update { it.copy(board = board, loading = false, loadError = null) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (g == generation) _state.update {
                    it.copy(loading = false, loadError = if (it.board != null) null else if (e is SnagError.Network)
                        "Couldn’t load feedback. Check your connection and try again." else "Couldn’t load feedback. Please try again.")
                }
            }
        }
    }

    fun selectTab(tab: Tab) = _state.update { it.copy(tab = tab, voteError = null) }
    fun selectFilter(filter: FeedbackFilter) = _state.update { it.copy(filter = filter) }
    fun search(query: String) = _state.update { it.copy(query = query) }
    fun titleChanged(title: String) = _state.update { it.copy(draftTitle = title) }

    fun openSuggest() = _state.update { it.copy(page = Page.SUGGEST, draftTitle = "", sendError = null, voteError = null) }
    fun openReport() = _state.update { it.copy(page = Page.REPORT, sendError = null, voteError = null) }

    /** Back to the board. False when the board is already showing (the caller closes the screen). */
    fun back(): Boolean {
        if (_state.value.page == Page.BOARD) return false
        _state.update { it.copy(page = Page.BOARD, sendError = null, sentMessage = null, draftTitle = "") }
        return true
    }

    /**
     * Votes for an idea, or takes the vote back; "I have this too" on a known issue. The row changes at once and
     * goes back to what it was if the server says no.
     */
    fun toggleVote(id: String) {
        val g = generation
        var before: FeedbackItem? = null
        _state.update { s ->
            val item = s.board?.find(id)
            if (item == null || id in s.voting) { before = null; return@update s }
            before = item
            val now = !item.voted
            s.copy(board = s.board?.replacing(id) { it.copy(voted = now, votes = it.votes?.let { v -> maxOf(0, v + if (now) 1 else -1) }) },
                voting = s.voting + id, voteError = null)
        }
        val was = before ?: return
        core.scope.launch {
            try {
                val r = core.feedback.vote(id, !was.voted, g)
                if (g == generation) _state.update { s ->
                    // A hidden count stays hidden; otherwise the server's count wins.
                    s.copy(board = s.board?.replacing(id) { it.copy(voted = r.voted, votes = if (it.votes == null) null else r.votes ?: it.votes) },
                        voting = s.voting - id)
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (g == generation) _state.update { s ->
                    s.copy(board = s.board?.replacing(id) { it.copy(voted = was.voted, votes = was.votes) }, voting = s.voting - id,
                        voteError = "Couldn’t save your vote. Please try again.")
                }
            }
        }
    }

    /** "Already requested? Vote instead": votes for the idea (never takes a vote back). */
    fun voteInstead(id: String) {
        if (_state.value.board?.find(id)?.voted == false) toggleVote(id)
    }

    fun submitIdea(title: String, details: String) {
        if (!FeedbackLogic.titleOk(title) || _state.value.sending) return
        val g = generation
        _state.update { it.copy(sending = true, sendError = null) }
        core.scope.launch {
            try {
                val item = core.feedback.submitIdea(title, details.take(FeedbackLogic.DETAILS_MAX), g)
                if (g == generation) _state.update { s ->
                    val board = s.board?.let { b -> b.copy(ideas = b.ideas.filter { it.id != item.id } + item.copy(mine = true)) }
                    s.copy(board = board, sending = false, page = Page.SUGGEST_SENT, draftTitle = "",
                        sentMessage = if (item.isPending) "Sent. It appears for everyone once it is reviewed." else "Sent.")
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (g == generation) _state.update { it.copy(sending = false, sendError = sendError(e)) }
            }
        }
    }

    fun reportProblem(body: String, attachment: DraftAttachment? = null) {
        if (!FeedbackLogic.reportOk(body) || _state.value.sending) return
        val g = generation
        val text = body.trim()
        val a = attempt?.takeIf { it.body == text && it.attachment === attachment }
            ?: Attempt(text, attachment, UUID.randomUUID().toString()).also { attempt = it }
        _state.update { it.copy(sending = true, sendError = null) }
        core.scope.launch {
            try {
                if (attachment != null && a.attachmentId == null) a.attachmentId = core.feedback.upload(attachment, g)
                core.feedback.reportProblem(text, listOfNotNull(a.attachmentId), a.clientId, core.feedback.context(), g)
                if (g == generation) {
                    attempt = null
                    _state.update { it.copy(sending = false, page = Page.REPORT_SENT, sentMessage = "Report sent. We'll reply in Messages.") }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (g == generation) _state.update { it.copy(sending = false, sendError = sendError(e)) }
            }
        }
    }

    companion object {
        fun sendError(e: Exception): String = when {
            e is SnagError.Api && e.code == "too_many_pending" -> "You already have 5 ideas waiting for review. Try again once they are reviewed."
            e is SnagError.Api && e.code == "feedback_off" -> "Feedback isn’t available right now."
            e is SnagError.Network -> "Couldn’t send. Check your connection and try again."
            else -> "Couldn’t send. Please try again."
        }
    }
}
