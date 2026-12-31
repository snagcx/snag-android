package cx.snag

import cx.snag.internal.Log
import cx.snag.internal.SnagCore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/** How an in-app message ended. */
sealed class InAppOutcome {
    data class Clicked(val index: Int) : InAppOutcome()
    data object Dismissed : InAppOutcome()
    /** Survey: index = option index (choice) or the score (NPS 0–10, rating 1–5). */
    data class Answered(val index: Int, val value: String, val comment: String) : InAppOutcome()
    data object ReviewRequested : InAppOutcome()
    data object OfferRedeemed : InAppOutcome()
}

/** Draws in-app messages. The SDK's UI module installs the default one; tests use a fake. */
fun interface InAppPresenter {
    /** Show [message]; call [finish] exactly once. Return false if it can't be shown now (no activity). */
    fun present(message: SnagInAppMessage, finish: (InAppOutcome) -> Unit): Boolean

    /** Called when [message] arrives (before it is shown), e.g. to start loading its image. */
    fun prefetch(message: SnagInAppMessage) {}

    /**
     * Take [message] off the screen without an outcome: the user it was for signed out or was switched. Called on
     * the main thread. Whatever `finish` is called with afterwards is ignored.
     */
    fun dismiss(message: SnagInAppMessage) {}
}

/** Shows one in-app message at a time, in arrival order, and reports what happened. */
internal class InAppCoordinator(private val core: SnagCore) {
    var presenter: InAppPresenter? = null
    private val seen = mutableSetOf<String>()
    private val queue = ArrayDeque<SnagInAppMessage>()
    @Volatile var current: SnagInAppMessage? = null; private set
    var gapMillis = 600L
    /** Bumped per presentation and on a user change: an outcome or refresh for an older one is ignored. */
    private var presentation = 0
    @Volatile private var userEpoch = 0
    /** Injectable clock for expiry checks. */
    var now: () -> Instant = { Instant.now() }

    /**
     * Logout or user switch: drop the previous user's queued messages, take the one on screen down and ignore
     * outcomes still to come.
     */
    fun userChanged() = core.main {
        userEpoch += 1
        presentation += 1
        queue.clear()
        seen.clear()
        val onScreen = current
        current = null
        if (onScreen != null) {
            try { presenter?.dismiss(onScreen) } catch (e: Exception) { Log.w { "Couldn't dismiss in-app ${onScreen.id}: ${e.message}" } }
        }
    }

    /**
     * [generation] is the identity the messages were fetched or pushed for. It's compared where they're queued (on
     * the main thread), so a logout or user switch that lands on the way there drops them.
     */
    fun receive(list: List<SnagInAppMessage>, generation: Int = core.session.generation) {
        core.main {
            if (generation != core.session.generation) return@main
            val now = now()
            for (m in list) {
                if (m.id in seen) continue
                if (m.expiresAt != null && !m.expiresAt.isAfter(now)) continue
                seen += m.id
                queue.addLast(m)
                try { presenter?.prefetch(m) } catch (e: Exception) { Log.w { "Couldn't prefetch in-app ${m.id}: ${e.message}" } }
            }
            showNext()
        }
    }

    fun showNext() = core.main {
        while (true) {
            if (current != null || Snag.inAppMessagesPaused) return@main
            val p = presenter ?: return@main
            val m = queue.removeFirstOrNull() ?: return@main
            // It may have expired while waiting behind another message.
            if (m.expiresAt != null && !m.expiresAt.isAfter(now())) continue
            if (Snag.shouldShowInAppMessage?.invoke(m) == false) { seen -= m.id; continue }
            current = m
            val token = ++presentation
            var done = false
            val finish = { outcome: InAppOutcome ->
                core.main { if (!done && token == presentation) { done = true; finished(m, outcome, token) } }
            }
            val ok = try { p.present(m) { outcome -> finish(outcome) } } catch (e: Exception) {
                // A presenter that fails on this message would fail on it again: drop it and go on to the next.
                Log.w { "Couldn't show in-app ${m.id}: ${e.message}" }
                if (token == presentation) { done = true; current = null; continue }
                return@main
            }
            if (token != presentation) return@main // the user changed while it was being put up
            if (!ok) {
                // No screen to show it on (the app is in the background, or between screens). Nobody saw it, so it
                // isn't reported: it waits at the front of the line for the next screen ([showNext] is called then).
                done = true
                current = null
                queue.addFirst(m)
                return@main
            }
            report(m, "shown")
            return@main
        }
    }

    private fun finished(m: SnagInAppMessage, outcome: InAppOutcome, token: Int) {
        when (outcome) {
            is InAppOutcome.Clicked -> {
                report(m, "clicked", outcome.index)
                m.buttons.getOrNull(outcome.index)?.let { core.perform(it.action) }
            }
            InAppOutcome.Dismissed -> report(m, "dismissed")
            is InAppOutcome.Answered -> {
                report(m, "clicked", outcome.index)
                val props = mutableMapOf<String, Any?>("message_id" to m.id, "answer" to outcome.value,
                    "question_type" to (m.survey?.kind?.name?.lowercase() ?: ""))
                if (m.survey != null && m.survey.kind != SnagInAppMessage.Survey.Kind.CHOICE) props["score"] = outcome.index
                if (outcome.comment.isNotEmpty()) props["comment"] = outcome.comment
                Snag.track("survey_answered", props)
            }
            InAppOutcome.ReviewRequested -> Unit
            InAppOutcome.OfferRedeemed -> report(m, "clicked", 0)
        }
        core.scope.launch {
            delay(gapMillis)
            core.main { if (token == presentation) { current = null; showNext() } }
        }
    }

    private fun report(m: SnagInAppMessage, type: String, index: Int? = null) {
        core.scope.launch {
            try {
                core.api.request("POST", "sdk/inapp/${m.id.pathSegment()}/events", buildJsonObject { put("type", type); index?.let { put("button_index", it) } })
            } catch (e: Exception) { Log.w { "Couldn't report in-app $type: ${e.message}" } }
        }
    }

    suspend fun refresh() {
        try {
            val epoch = userEpoch
            val g = core.session.generation
            val res = core.api.request("GET", "sdk/inapp")?.obj()
            // Fetched for a user who has since signed out: not theirs to show.
            if (epoch != userEpoch || g != core.session.generation) return
            receive(res?.arrAt("data")?.mapNotNull { it.obj()?.let(SnagInAppMessage::parse) } ?: emptyList(), g)
        } catch (e: Exception) { Log.w { "Couldn't fetch in-app messages: ${e.message}" } }
    }
}
