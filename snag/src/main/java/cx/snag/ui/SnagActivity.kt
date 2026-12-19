package cx.snag.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import cx.snag.Snag
import cx.snag.SnagCancelFlowResult
import cx.snag.internal.Log

/** Hosts the SDK's full-screen UI: messenger, help center, article, cancel flow, referral sheet. */
class SnagActivity : ComponentActivity() {
    companion object {
        internal const val ROUTE = "cx.snag.route"
        internal const val CONVERSATION = "cx.snag.conversation"
        internal const val START_NEW = "cx.snag.start_new"
        internal const val ARTICLE = "cx.snag.article"

        internal fun messenger(conversationId: String?, startNew: Boolean): Intent.() -> Unit = {
            putExtra(ROUTE, "messenger"); conversationId?.let { putExtra(CONVERSATION, it) }; putExtra(START_NEW, startNew)
        }
        internal fun help(): Intent.() -> Unit = { putExtra(ROUTE, "help") }
        internal fun article(id: String): Intent.() -> Unit = { putExtra(ROUTE, "article"); putExtra(ARTICLE, id) }
        internal fun cancelFlow(): Intent.() -> Unit = { putExtra(ROUTE, "cancel") }
        internal fun referrals(): Intent.() -> Unit = { putExtra(ROUTE, "referrals") }

        /** Set by Snag.presentCancelFlow; called once with the outcome. */
        @Volatile internal var cancelCompletion: ((SnagCancelFlowResult) -> Unit)? = null
    }

    /** Screen state that survives rotation. */
    internal class Model : ViewModel() {
        var nav: SnagNavigator? = null
        var cancel: CancelFlowModel? = null
        var cancelDone = false
        var referrals: ReferralModel? = null
        override fun onCleared() { cancel?.close(); nav?.closeAll(); referrals?.close() }
    }

    private val model: Model by viewModels()
    private val route: String get() = intent.getStringExtra(ROUTE) ?: "messenger"

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val core = Snag.core
        if (core == null) {
            Log.e { "Snag isn't configured" }
            if (route == "cancel") completeCancel(SnagCancelFlowResult.DISMISSED)
            setContent { Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) { Text("Call Snag.configure(context, appKey) first.") } }
            return
        }
        if (route == "cancel") {
            val flow = model.cancel ?: CancelFlowModel(core).also { model.cancel = it }
            setContent {
                SnagThemed(core.session.settings, controlSystemBars = true) {
                    BackHandler { completeCancel(SnagCancelFlowResult.DISMISSED) }
                    CancelFlowScreen(
                        flow,
                        done = ::completeCancel,
                        onChat = { conversationId ->
                            completeCancel(SnagCancelFlowResult.CHATTING)
                            if (conversationId != null) Snag.presentMessenger(this, conversationId)
                        },
                        manageSubscription = {
                            Snag.track("cancel_flow_continued_to_store")
                            ActivityTracker.openUrl(this, Snag.manageSubscriptionUri(this, flow.productId).toString())
                            completeCancel(SnagCancelFlowResult.PROCEEDED_TO_CANCEL)
                        },
                    )
                }
            }
            return
        }
        if (route == "referrals") {
            val referrals = model.referrals ?: ReferralModel(core).also { model.referrals = it }
            setContent {
                SnagThemed(core.session.settings, controlSystemBars = true) {
                    ReferralScreen(referrals, onClose = ::finish)
                }
            }
            return
        }
        val nav = model.nav ?: when (route) {
            "help" -> SnagNavigator.help()
            "article" -> SnagNavigator.article(intent.getStringExtra(ARTICLE) ?: "")
            else -> SnagNavigator.messenger(intent.getStringExtra(CONVERSATION), intent.getBooleanExtra(START_NEW, false))
        }.also { model.nav = it }
        setContent { SnagNavHost(nav, onClose = ::finish, controlSystemBars = true) }
    }

    /** Reports the cancel flow result exactly once, then closes. */
    private fun completeCancel(result: SnagCancelFlowResult) {
        if (!model.cancelDone) {
            model.cancelDone = true
            val cb = cancelCompletion
            cancelCompletion = null
            cb?.invoke(result)
        }
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        if (isFinishing && route == "cancel") completeCancel(SnagCancelFlowResult.DISMISSED)
        super.onDestroy()
    }
}
