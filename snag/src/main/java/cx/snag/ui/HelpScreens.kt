package cx.snag.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cx.snag.Snag
import cx.snag.SnagArticleSummary
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun HelpHomeScreen(nav: SnagNavigator, screen: Screen.HelpHome, onClose: () -> Unit) {
    LaunchedEffect(screen) {
        if (screen.loaded) return@LaunchedEffect
        try {
            val home = Snag.core?.helpHome() ?: return@LaunchedEffect
            screen.collections = home.collections.filter { it.articleCount > 0 }
            screen.popular = home.popular
            screen.error = null
            screen.loaded = true
        } catch (e: Exception) { screen.error = e.message ?: "Couldn't load help articles" }
    }
    LaunchedEffect(screen.query) {
        val q = screen.query.trim()
        if (q.length < 2) { screen.results = null; return@LaunchedEffect }
        delay(300)
        runCatching { Snag.core?.searchArticles(query = q) }.getOrNull()?.let { screen.results = it }
    }
    SnagScaffold(nav, onClose, title = { Text("Help", fontWeight = FontWeight.SemiBold) }) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                OutlinedTextField(
                    screen.query, { screen.query = it },
                    Modifier.fillMaxWidth().padding(16.dp).testTag("snag.help.search"),
                    placeholder = { Text("Search for help") },
                    leadingIcon = { Icon(Icons.Filled.Search, null) },
                    trailingIcon = {
                        if (screen.query.isNotEmpty()) IconButton(onClick = { screen.query = "" }) { Icon(Icons.Filled.Clear, "Clear search") }
                    },
                    singleLine = true, shape = RoundedCornerShape(14.dp),
                )
            }
            val results = screen.results
            if (results != null) {
                section(if (results.isEmpty()) "No articles match “${screen.query.trim()}”" else "Results")
                articleRows(results, nav)
                if (results.isEmpty()) item { MessageUsRow(nav) }
            } else {
                if (screen.collections.isNotEmpty()) {
                    section("Topics")
                    items(screen.collections, key = { "c" + it.id }) { c ->
                        Row(
                            Modifier.fillMaxWidth().clickable { nav.push(Screen.Collection(c)) }.padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Folder, null, tint = LocalSnagPrimary.current)
                            Spacer(Modifier.size(12.dp))
                            Text(c.name, Modifier.weight(1f))
                            Text("${c.articleCount}", style = MaterialTheme.typography.bodySmall, color = mutedColor)
                        }
                    }
                }
                if (screen.popular.isNotEmpty()) {
                    section("Popular")
                    articleRows(screen.popular, nav)
                }
                if (!screen.loaded && screen.error == null) {
                    item { Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
                }
                if (nav.standaloneHelp) item { MessageUsRow(nav) }
            }
            screen.error?.let { e -> item { Text(e, Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = mutedColor) } }
        }
    }
}

private fun LazyListScope.section(title: String) = item {
    Text(title, Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = mutedColor)
}

private fun LazyListScope.articleRows(list: List<SnagArticleSummary>, nav: SnagNavigator) =
    items(list, key = { "a" + it.id }) { a -> ArticleRow(a) { nav.push(Screen.Article(a.id)) } }

@Composable
private fun ArticleRow(a: SnagArticleSummary, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).testTag("snag.help.article.row").padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(a.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        if (a.excerpt.isNotEmpty()) {
            Text(a.excerpt.plainText().replace("#", ""), style = MaterialTheme.typography.bodySmall, color = mutedColor,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** "Still need help? Message us" → a new conversation. */
@Composable
private fun MessageUsRow(nav: SnagNavigator) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { nav.push(Screen.Conversation(null)) }.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Filled.Chat, null, tint = LocalSnagPrimary.current)
        Spacer(Modifier.size(12.dp))
        Text("Still need help? Message us", color = LocalSnagPrimary.current)
    }
}

@Composable
internal fun CollectionScreen(nav: SnagNavigator, screen: Screen.Collection, onClose: () -> Unit) {
    LaunchedEffect(screen) {
        if (screen.articles == null) screen.articles = runCatching { Snag.core?.searchArticles(collectionId = screen.collection.id) }.getOrNull() ?: emptyList()
    }
    SnagScaffold(nav, onClose, title = { Text(screen.collection.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }) { padding ->
        val articles = screen.articles
        if (articles == null) {
            Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            LazyColumn(Modifier.padding(padding).fillMaxSize()) { articleRows(articles, nav) }
        }
    }
}

@Composable
internal fun ArticleScreen(nav: SnagNavigator, screen: Screen.Article, onClose: () -> Unit) {
    SnagScaffold(nav, onClose, title = {}) { padding ->
        ArticleContent(screen, Modifier.padding(padding)) { nav.push(Screen.Conversation(null)) }
    }
}

/** One article from Markdown with "Was this helpful?" feedback. [messageUs] null hides the follow-up link. */
@Composable
internal fun ArticleContent(screen: Screen.Article, modifier: Modifier = Modifier, messageUs: (() -> Unit)?) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(screen) {
        if (screen.article != null) return@LaunchedEffect
        try { screen.article = Snag.core?.article(screen.id) } catch (e: Exception) { screen.error = e.message ?: "Couldn't load the article" }
    }
    Box(modifier.fillMaxSize()) {
        val a = screen.article
        when {
            a != null -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(a.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
                MarkdownBody(a.body)
                HorizontalDivider(Modifier.padding(top = 8.dp))
                val voted = screen.voted
                if (voted != null) {
                    Text(if (voted) "Thanks! Glad it helped." else "Thanks for telling us.", style = MaterialTheme.typography.bodyMedium)
                    if (!voted && messageUs != null) {
                        Row(Modifier.clickable(role = Role.Button, onClick = messageUs).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Filled.Chat, null, tint = LocalSnagPrimary.current)
                            Spacer(Modifier.size(8.dp))
                            Text("Still need help? Message us", color = LocalSnagPrimary.current)
                        }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Was this helpful?", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        listOf(true, false).forEach { helpful ->
                            OutlinedButton(onClick = {
                                screen.voted = helpful
                                scope.launch { Snag.core?.articleFeedback(screen.id, helpful) }
                            }) {
                                Icon(if (helpful) Icons.Filled.ThumbUp else Icons.Filled.ThumbDown, null, Modifier.size(16.dp))
                                Spacer(Modifier.size(6.dp))
                                Text(if (helpful) "Yes" else "No")
                            }
                        }
                    }
                }
            }
            screen.error != null -> Text(screen.error!!, Modifier.align(Alignment.Center).padding(40.dp), color = mutedColor)
            else -> CircularProgressIndicator(Modifier.align(Alignment.Center))
        }
    }
}
