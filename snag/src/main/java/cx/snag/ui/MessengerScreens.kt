package cx.snag.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CheckCircleOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cx.snag.MessengerStore
import cx.snag.Snag
import cx.snag.SnagConversation

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MessengerHome(nav: SnagNavigator, screen: Screen.Home, store: MessengerStore, onClose: () -> Unit) {
    val state by store.state.collectAsState()
    val primary = LocalSnagPrimary.current
    // Asked once, when the messenger home first shows, and remembered by the SDK: nothing is fetched at SDK start.
    LaunchedEffect(screen) { Snag.core?.let { screen.feedback = it.feedback.isEnabled() } }
    SnagScaffold(nav, onClose, title = { Text(state.settings.teamName ?: "Support", fontWeight = FontWeight.SemiBold) }) { padding ->
        PullToRefreshBox(
            isRefreshing = state.isLoading && state.conversations.isNotEmpty(),
            onRefresh = { store.refresh() },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp)) {
                item {
                    val first = state.user?.name?.split(" ")?.firstOrNull { it.isNotEmpty() }
                    Text(if (first != null) "Hi $first 👋" else "Hi there 👋", style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 8.dp).semantics { heading() })
                    val subtitle = greetingSubtitle(state.settings.greeting)
                    if (subtitle.isNotEmpty()) Text(subtitle, color = mutedColor, modifier = Modifier.padding(top = 6.dp))
                    Spacer(Modifier.size(20.dp))
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cardColor)
                            .clickable(role = Role.Button) { nav.push(Screen.Conversation(null)) }
                            .testTag("snag.messenger.new").padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Send us a message", fontWeight = FontWeight.SemiBold)
                            state.settings.replyTime?.let { Text("The team $it", style = MaterialTheme.typography.bodySmall, color = mutedColor) }
                        }
                        Icon(Icons.AutoMirrored.Filled.Send, null, tint = primary)
                    }
                    Spacer(Modifier.size(20.dp))
                }
                item { HelpPreview(nav, screen); Spacer(Modifier.size(20.dp)) }
                if (screen.feedback) item {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cardColor)
                            .clickable(role = Role.Button) { nav.push(Screen.Feedback()) }
                            .testTag("snag.messenger.feedback").padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Feedback", fontWeight = FontWeight.SemiBold)
                            Text("Suggest a feature or report a problem", style = MaterialTheme.typography.bodySmall, color = mutedColor)
                        }
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = mutedColor)
                    }
                    Spacer(Modifier.size(20.dp))
                }
                if (state.conversations.isNotEmpty()) {
                    item {
                        Text("Your conversations", style = MaterialTheme.typography.titleSmall, color = mutedColor,
                            modifier = Modifier.padding(bottom = 8.dp).semantics { heading() })
                    }
                    items(state.conversations, key = { it.id }) { c ->
                        ConversationRow(c) { nav.push(Screen.Conversation(c.id)) }
                        if (c.id != state.conversations.last().id) HorizontalDivider(Modifier.padding(start = 52.dp))
                    }
                } else if (state.isLoading) {
                    item { Box(Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
                }
                state.error?.let { e ->
                    item {
                        Row(Modifier.padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.WarningAmber, null, tint = mutedColor, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(e, style = MaterialTheme.typography.bodySmall, color = mutedColor)
                        }
                    }
                }
            }
        }
    }
}

/** The dashboard greeting without its own salutation, since the title already says hi. */
internal fun greetingSubtitle(greeting: String?): String {
    val g = greeting ?: "How can we help?"
    val stripped = g.replace(Regex("""^\s*(hi|hello|hey)( there)?[!,.]?\s*""", RegexOption.IGNORE_CASE), "")
    return stripped.ifEmpty { g }
}

/** "Search for help" + popular articles on the messenger home. */
@Composable
private fun HelpPreview(nav: SnagNavigator, screen: Screen.Home) {
    LaunchedEffect(screen) { if (screen.popular == null) screen.popular = runCatching { Snag.core?.helpHome()?.popular }.getOrNull() }
    val popular = screen.popular ?: emptyList()
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cardColor)) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button) { nav.push(Screen.HelpHome()) }.testTag("snag.help.search").padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Search, null, tint = mutedColor)
            Spacer(Modifier.width(8.dp))
            Text("Search for help", color = mutedColor, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = mutedColor)
        }
        popular.take(3).forEach { a ->
            HorizontalDivider(Modifier.padding(start = 14.dp))
            Row(
                Modifier.fillMaxWidth().clickable { nav.push(Screen.Article(a.id)) }.testTag("snag.help.article.row").padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(a.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = mutedColor)
            }
        }
    }
}

@Composable
private fun ConversationRow(c: SnagConversation, onClick: () -> Unit) {
    val context = LocalContext.current
    val primary = LocalSnagPrimary.current
    val author = when (c.lastMessageAuthor) { "user" -> "You"; "ai" -> "AI agent"; else -> "Support" }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).testTag("snag.conversation.row").padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(author, c.lastMessageAuthor)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.subject.ifEmpty { author }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium, fontWeight = if (c.unreadCount > 0) FontWeight.SemiBold else FontWeight.Normal)
                c.lastMessageAt?.let { Text(context.shortTime(it), style = MaterialTheme.typography.labelSmall, color = mutedColor) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.lastMessagePreview.plainText(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = mutedColor)
                if (c.unreadCount > 0) {
                    Text("${c.unreadCount}", color = LocalSnagTheme.current.onPrimary, style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(start = 6.dp).clip(CircleShape).background(primary).padding(horizontal = 6.dp, vertical = 2.dp))
                }
                if (c.status == "closed") {
                    Icon(Icons.Filled.CheckCircleOutline, "Closed", tint = mutedColor, modifier = Modifier.padding(start = 6.dp).size(14.dp))
                }
            }
        }
    }
}
