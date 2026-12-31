package cx.snag.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cx.snag.ConversationStore
import cx.snag.MessengerStore
import cx.snag.SnagArticle
import cx.snag.SnagArticleSummary
import cx.snag.SnagHelpCollection
import java.util.UUID

/** One entry of the SDK's in-activity back stack. Entries hold their own state so it survives navigation. */
internal sealed class Screen {
    val key: String = UUID.randomUUID().toString()

    class Home : Screen() {
        var popular by mutableStateOf<List<SnagArticleSummary>?>(null)
        /** The app has feedback on: the home shows its "Feedback" entry. */
        var feedback by mutableStateOf(false)
    }
    class Conversation(val id: String?) : Screen() {
        var store: ConversationStore? = null
        var loaded = false
        /** The thread this screen shows now: a new conversation gets its id with the first message. */
        val currentId: String? get() = store?.state?.value?.conversationId ?: id
    }
    class HelpHome : Screen() {
        var collections by mutableStateOf<List<SnagHelpCollection>>(emptyList())
        var popular by mutableStateOf<List<SnagArticleSummary>>(emptyList())
        var results by mutableStateOf<List<SnagArticleSummary>?>(null)
        var query by mutableStateOf("")
        var error by mutableStateOf<String?>(null)
        var loaded = false
    }
    class Collection(val collection: SnagHelpCollection) : Screen() {
        var articles by mutableStateOf<List<SnagArticleSummary>?>(null)
    }
    /** Feedback opened from the messenger home. */
    class Feedback : Screen() {
        var model: FeedbackModel? = null
    }
    class Article(val id: String) : Screen() {
        var article by mutableStateOf<SnagArticle?>(null)
        var error by mutableStateOf<String?>(null)
        var voted by mutableStateOf<Boolean?>(null)
    }
}

internal class SnagNavigator(initial: List<Screen>) {
    val stack = mutableStateListOf<Screen>().apply { addAll(initial) }
    val top: Screen get() = stack.last()
    val canPop: Boolean get() = stack.size > 1
    /** The help center was opened on its own (not from the messenger). */
    val standaloneHelp: Boolean get() = stack.first() is Screen.HelpHome
    var messenger: MessengerStore? = null

    fun push(s: Screen) { stack.add(s) }
    var onPopped: ((String) -> Unit)? = null

    fun pop(): Boolean {
        if (!canPop) return false
        val popped = stack.removeAt(stack.lastIndex)
        (popped as? Screen.Conversation)?.store?.close()
        (popped as? Screen.Feedback)?.model?.close()
        onPopped?.invoke(popped.key)
        return true
    }

    /** Release every store (the screens are gone for good). */
    fun closeAll() {
        stack.forEach { (it as? Screen.Conversation)?.store?.close(); (it as? Screen.Feedback)?.model?.close() }
        messenger?.close()
    }

    /**
     * Go to a conversation (or a new one) from wherever the messenger is now: a reply notification tapped, or the
     * messenger asked for again, while it is already open. Nothing is added when that thread is already on top.
     */
    fun open(conversationId: String?, startNew: Boolean) {
        if (stack.none { it is Screen.Home }) return // a help center on its own has no conversations
        val top = top
        when {
            conversationId != null -> {
                if ((top as? Screen.Conversation)?.currentId == conversationId) return
                val at = stack.indexOfLast { (it as? Screen.Conversation)?.currentId == conversationId }
                if (at >= 0) { while (stack.lastIndex > at) pop() } else push(Screen.Conversation(conversationId))
            }
            startNew -> if (!(top is Screen.Conversation && top.currentId == null)) push(Screen.Conversation(null))
        }
    }

    fun conversationStore(screen: Screen.Conversation): ConversationStore? =
        screen.store ?: messenger?.conversationStore(screen.id)?.also { screen.store = it }

    companion object {
        fun messenger(conversationId: String?, startNew: Boolean) = SnagNavigator(
            listOf(Screen.Home()) + when {
                conversationId != null -> listOf(Screen.Conversation(conversationId))
                startNew -> listOf(Screen.Conversation(null))
                else -> emptyList()
            },
        )
        fun help() = SnagNavigator(listOf(Screen.HelpHome()))
        fun article(id: String) = SnagNavigator(listOf(Screen.Article(id)))
    }
}

/**
 * The Snag messenger (home, conversations, help articles), for embedding in your own Compose UI.
 * `Snag.presentMessenger()` shows the same screens in their own activity.
 */
@Composable
fun SnagMessenger(conversationId: String? = null, startNewConversation: Boolean = false, onClose: () -> Unit) {
    val nav = remember { SnagNavigator.messenger(conversationId, startNewConversation) }
    androidx.compose.runtime.DisposableEffect(nav) { onDispose { nav.closeAll() } }
    SnagNavHost(nav, onClose)
}

@Composable
internal fun SnagNavHost(nav: SnagNavigator, onClose: () -> Unit, controlSystemBars: Boolean = false) {
    val messenger = remember { nav.messenger ?: MessengerStore.make()?.also { nav.messenger = it } }
    if (messenger == null) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Call Snag.configure(context, appKey) before showing Snag screens.")
        }
        return
    }
    val state by messenger.state.collectAsState()
    BackHandler { if (!nav.pop()) onClose() }
    val holder = rememberSaveableStateHolder()
    nav.onPopped = { holder.removeState(it) }
    val first = remember { booleanArrayOf(true) }
    SnagThemed(state.settings, controlSystemBars) {
        val top = nav.top
        LaunchedEffect(top) {
            // Load once on open, and refresh the conversation list whenever home shows again.
            if (first[0] || top is Screen.Home) messenger.refresh()
            first[0] = false
        }
        holder.SaveableStateProvider(top.key) {
            when (top) {
                is Screen.Home -> MessengerHome(nav, top, messenger, onClose)
                is Screen.Conversation -> ConversationScreen(nav, top, messenger)
                is Screen.HelpHome -> HelpHomeScreen(nav, top, onClose)
                is Screen.Collection -> CollectionScreen(nav, top, onClose)
                is Screen.Article -> ArticleScreen(nav, top, onClose)
                is Screen.Feedback -> {
                    val model = remember(top) { top.model ?: cx.snag.Snag.core?.let { FeedbackModel(it) }?.also { top.model = it } }
                    if (model != null) FeedbackScreen(model, onClose, onBack = { if (!nav.pop()) onClose() })
                }
            }
        }
    }
}

/** Scaffold with the shared top bar: back arrow when there's somewhere to go back to, else close. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SnagScaffold(
    nav: SnagNavigator?,
    onClose: () -> Unit,
    title: @Composable () -> Unit,
    actions: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = title,
                navigationIcon = {
                    if (nav?.canPop == true) {
                        IconButton(onClick = { nav.pop() }, Modifier.testTag("snag.back")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    } else {
                        IconButton(onClick = onClose, Modifier.testTag("snag.close")) {
                            Icon(Icons.Filled.Close, contentDescription = "Close")
                        }
                    }
                },
                actions = { actions() },
            )
        },
        bottomBar = bottomBar,
        content = content,
    )
}
