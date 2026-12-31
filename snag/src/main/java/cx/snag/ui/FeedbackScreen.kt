package cx.snag.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cx.snag.DraftAttachment
import cx.snag.FeedbackFilter
import cx.snag.FeedbackItem
import cx.snag.FeedbackLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Feedback screen: suggest a feature or report a problem, with the ideas to vote on and the known issues.
 * [onBack] is set when it was opened from the messenger home (a back arrow instead of a close button).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FeedbackScreen(model: FeedbackModel, onClose: () -> Unit, onBack: (() -> Unit)? = null) {
    val state by model.state.collectAsState()
    val inner = state.page != FeedbackModel.Page.BOARD
    BackHandler(enabled = inner) { model.back() }
    Scaffold(topBar = {
        TopAppBar(
            title = {
                Text(when (state.page) {
                    FeedbackModel.Page.SUGGEST, FeedbackModel.Page.SUGGEST_SENT -> "Suggest a feature"
                    FeedbackModel.Page.REPORT, FeedbackModel.Page.REPORT_SENT -> "Report a problem"
                    else -> "Feedback"
                }, fontWeight = FontWeight.SemiBold)
            },
            navigationIcon = {
                if (inner || onBack != null) {
                    IconButton({ if (!model.back()) onBack?.invoke() }, Modifier.testTag("snag.feedback.back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                } else {
                    IconButton(onClose, Modifier.testTag("snag.feedback.close")) { Icon(Icons.Filled.Close, contentDescription = "Close") }
                }
            },
        )
    }) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            val board = state.board
            when {
                board == null && state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                board == null -> Message(state.loadError ?: "", Modifier.align(Alignment.Center)) {
                    TextButton({ model.load() }, Modifier.testTag("snag.feedback.retry")) { Text("Try again") }
                }
                // Switched off while the screen was open, or since the messenger home last checked.
                !board.enabled -> Message("Feedback isn’t available right now.", Modifier.align(Alignment.Center).testTag("snag.feedback.off"))
                else -> when (state.page) {
                    FeedbackModel.Page.BOARD -> Board(model, state)
                    FeedbackModel.Page.SUGGEST -> SuggestForm(model, state)
                    FeedbackModel.Page.REPORT -> ReportForm(model, state)
                    FeedbackModel.Page.SUGGEST_SENT, FeedbackModel.Page.REPORT_SENT -> Sent(state.sentMessage ?: "Sent.") { model.back() }
                }
            }
        }
    }
}

@Composable
private fun Message(text: String, modifier: Modifier = Modifier, action: @Composable () -> Unit = {}) {
    Column(modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, color = mutedColor, textAlign = TextAlign.Center)
        action()
    }
}

// --- board ----------------------------------------------------------------------------------------------------

@Composable
private fun Board(model: FeedbackModel, state: FeedbackModel.State) {
    val primary = LocalSnagPrimary.current
    LazyColumn(Modifier.fillMaxSize().testTag("snag.feedback.list"), contentPadding = PaddingValues(bottom = 24.dp)) {
        item(key = "choices") {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Choice(Icons.Filled.Lightbulb, "Suggest a feature", "Others can vote on it",
                    Modifier.weight(1f).fillMaxHeight().testTag("snag.feedback.suggest")) { model.openSuggest() }
                Choice(Icons.Filled.BugReport, "Report a problem", "Private, we reply to you",
                    Modifier.weight(1f).fillMaxHeight().testTag("snag.feedback.report")) { model.openReport() }
            }
        }
        item(key = "tabs") {
            TabRow(
                selectedTabIndex = state.tab.ordinal, containerColor = MaterialTheme.colorScheme.surface, contentColor = primary,
                indicator = { positions ->
                    if (state.tab.ordinal < positions.size) TabRowDefaults.SecondaryIndicator(Modifier.tabIndicatorOffset(positions[state.tab.ordinal]), color = primary)
                },
            ) {
                FeedbackModel.Tab.entries.forEach { tab ->
                    Tab(selected = state.tab == tab, onClick = { model.selectTab(tab) }, selectedContentColor = primary, unselectedContentColor = mutedColor,
                        modifier = Modifier.testTag("snag.feedback.tab.${tab.name.lowercase()}"),
                        text = { Text(tab.label, fontWeight = if (state.tab == tab) FontWeight.SemiBold else FontWeight.Normal) })
                }
            }
        }
        state.voteError?.let { e ->
            item(key = "vote_error") {
                Text(e, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp).testTag("snag.feedback.vote_error"))
            }
        }
        if (state.tab == FeedbackModel.Tab.IDEAS) ideasTab(model, state) else problemsTab(model, state)
    }
}

@Composable
private fun Choice(icon: ImageVector, title: String, subtitle: String, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clip(RoundedCornerShape(14.dp)).background(cardColor).clickable(role = Role.Button, onClick = onClick).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, null, Modifier.size(24.dp), tint = LocalSnagPrimary.current)
        Spacer(Modifier.size(4.dp))
        Text(title, fontWeight = FontWeight.SemiBold)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = mutedColor)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
private fun androidx.compose.foundation.lazy.LazyListScope.ideasTab(model: FeedbackModel, state: FeedbackModel.State) {
    item(key = "search") {
        // Typed text is kept here so the keyboard never waits for the model.
        var query by rememberSaveable { mutableStateOf(state.query) }
        OutlinedTextField(query, { query = it; model.search(it) }, Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp).testTag("snag.feedback.search"),
            placeholder = { Text("Search ideas") }, singleLine = true, shape = RoundedCornerShape(12.dp),
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = mutedColor) },
            trailingIcon = {
                if (query.isNotEmpty()) IconButton({ query = ""; model.search("") }) { Icon(Icons.Filled.Cancel, "Clear search", tint = mutedColor) }
            })
    }
    item(key = "chips") {
        LazyRow(contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(FeedbackFilter.entries) { f ->
                FilterChip(selected = state.filter == f, onClick = { model.selectFilter(f) }, label = { Text(f.label) },
                    modifier = Modifier.testTag("snag.feedback.chip.${f.name.lowercase()}"))
            }
        }
    }
    val ideas = state.ideas
    if (ideas.isEmpty()) item(key = "no_ideas") {
        Message(when {
            state.query.isNotBlank() -> "No ideas match your search."
            state.filter == FeedbackFilter.MY_VOTES -> "You haven’t voted for anything yet."
            state.filter == FeedbackFilter.TOP || state.filter == FeedbackFilter.NEW -> "No ideas yet. Be the first to suggest one."
            else -> "Nothing here yet."
        }, Modifier.fillMaxWidth().testTag("snag.feedback.ideas.empty"))
    }
    items(ideas, key = { it.id }) { idea -> IdeaRow(idea, state.showVotes) { model.toggleVote(idea.id) } }
}

@Composable
private fun IdeaRow(idea: FeedbackItem, showVotes: Boolean, onVote: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp).testTag("snag.feedback.idea.${idea.id}"),
        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        VoteButton(idea, showVotes, onVote)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(idea.title, fontWeight = FontWeight.Medium)
            if (idea.body.isNotBlank()) Text(idea.body, style = MaterialTheme.typography.bodySmall, color = mutedColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
            FeedbackLogic.statusLabel(idea)?.let { Tag(it, quiet = idea.isPending) }
            if (idea.note.isNotBlank()) Text(idea.note, style = MaterialTheme.typography.bodySmall, color = mutedColor)
            if (idea.isPending && idea.mine) Text("Only you can see this", style = MaterialTheme.typography.bodySmall, color = mutedColor)
        }
    }
}

/** The up arrow with the count under it. One control for a screen reader: what it does, the count and whether it is on. */
@Composable
private fun VoteButton(idea: FeedbackItem, showVotes: Boolean, onVote: () -> Unit) {
    val primary = LocalSnagPrimary.current
    val count = idea.votes?.takeIf { showVotes }
    val label = "Vote for ${idea.title}" + (count?.let { if (it == 1) ", 1 vote" else ", $it votes" } ?: "")
    Column(
        Modifier.widthIn(min = 52.dp).heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
            .background(if (idea.voted) primary.copy(alpha = 0.14f) else cardColor)
            .toggleable(value = idea.voted, role = Role.Button, onValueChange = { onVote() })
            .semantics { contentDescription = label; stateDescription = if (idea.voted) "Voted" else "Not voted" }
            .testTag("snag.feedback.vote.${idea.id}").padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Icon(Icons.Filled.KeyboardArrowUp, null, tint = if (idea.voted) primary else mutedColor)
        if (count != null) Text("$count", Modifier.clearAndSetSemantics { }, style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold, color = if (idea.voted) primary else MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
private fun Tag(text: String, quiet: Boolean = false) {
    val primary = LocalSnagPrimary.current
    Text(text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, color = if (quiet) mutedColor else primary,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (quiet) cardColor else primary.copy(alpha = 0.14f)).padding(horizontal = 8.dp, vertical = 3.dp))
}

@OptIn(ExperimentalMaterial3Api::class)
private fun androidx.compose.foundation.lazy.LazyListScope.problemsTab(model: FeedbackModel, state: FeedbackModel.State) {
    val issues = state.issues
    if (issues.isEmpty()) item(key = "no_issues") {
        Message("No known issues right now.", Modifier.fillMaxWidth().testTag("snag.feedback.issues.empty"))
    } else item(key = "issues_title") {
        Text("Known issues", style = MaterialTheme.typography.titleSmall, color = mutedColor,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 4.dp).semantics { heading() })
    }
    items(issues, key = { it.id }) { issue -> IssueRow(issue) { model.toggleVote(issue.id) } }
    item(key = "report") {
        OutlinedButton({ model.openReport() }, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).heightIn(min = 48.dp)
            .testTag("snag.feedback.issues.report"), shape = RoundedCornerShape(12.dp)) { Text("Report a problem") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IssueRow(issue: FeedbackItem, onToggle: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(cardColor)
        .padding(16.dp).testTag("snag.feedback.issue.${issue.id}"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(issue.title, fontWeight = FontWeight.Medium)
        if (issue.body.isNotBlank()) Text(issue.body, style = MaterialTheme.typography.bodySmall, color = mutedColor)
        FeedbackLogic.statusLabel(issue)?.let { Tag(it) }
        if (issue.note.isNotBlank()) Text(issue.note, style = MaterialTheme.typography.bodySmall)
        Text(FeedbackLogic.affected(issue.votes), style = MaterialTheme.typography.bodySmall, color = mutedColor)
        FilterChip(selected = issue.voted, onClick = onToggle, label = { Text("I have this too") },
            leadingIcon = if (issue.voted) ({ Icon(Icons.Filled.Check, null, Modifier.size(18.dp)) }) else null,
            modifier = Modifier.semantics {
                contentDescription = "I have this too: ${issue.title}"; stateDescription = if (issue.voted) "On" else "Off"
            }.testTag("snag.feedback.metoo.${issue.id}"))
    }
}

// --- suggest a feature ----------------------------------------------------------------------------------------

@Composable
private fun SuggestForm(model: FeedbackModel, state: FeedbackModel.State) {
    var title by rememberSaveable { mutableStateOf("") }
    var details by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedTextField(title, { title = it.take(FeedbackLogic.TITLE_MAX); model.titleChanged(title) },
            Modifier.fillMaxWidth().testTag("snag.feedback.suggest.title"), label = { Text("Title") }, singleLine = true,
            supportingText = { Text("${title.length}/${FeedbackLogic.TITLE_MAX}") },
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        val similar = state.similar
        if (similar.isNotEmpty()) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(cardColor).padding(vertical = 8.dp)
            .testTag("snag.feedback.similar")) {
            Text("Already requested? Vote instead", style = MaterialTheme.typography.labelLarge, color = mutedColor,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).semantics { heading() })
            similar.forEach { idea -> SimilarRow(idea, state.showVotes) { model.voteInstead(idea.id) } }
        }
        OutlinedTextField(details, { details = it.take(FeedbackLogic.DETAILS_MAX) }, Modifier.fillMaxWidth().testTag("snag.feedback.suggest.details"),
            label = { Text("Details (optional)") }, minLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        state.sendError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        SendButton("Send", enabled = FeedbackLogic.titleOk(title), busy = state.sending, tag = "snag.feedback.suggest.send") {
            model.submitIdea(title, details)
        }
    }
}

@Composable
private fun SimilarRow(idea: FeedbackItem, showVotes: Boolean, onVote: () -> Unit) {
    val primary = LocalSnagPrimary.current
    val count = idea.votes?.takeIf { showVotes }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = !idea.voted, role = Role.Button, onClick = onVote)
            .semantics(mergeDescendants = true) {
                contentDescription = "Vote for ${idea.title}"; stateDescription = if (idea.voted) "Voted" else "Not voted"
            }.testTag("snag.feedback.similar.${idea.id}").padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(if (idea.voted) Icons.Filled.Check else Icons.Filled.KeyboardArrowUp, null, tint = if (idea.voted) primary else mutedColor)
        Text(idea.title, Modifier.weight(1f).clearAndSetSemantics { }, style = MaterialTheme.typography.bodyMedium)
        Text(if (idea.voted) "Voted" else count?.toString() ?: "Vote", Modifier.clearAndSetSemantics { },
            style = MaterialTheme.typography.labelMedium, color = if (idea.voted) primary else mutedColor)
    }
}

// --- report a problem -----------------------------------------------------------------------------------------

@Composable
private fun ReportForm(model: FeedbackModel, state: FeedbackModel.State) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var body by rememberSaveable { mutableStateOf("") }
    var screenshot by remember { mutableStateOf<DraftAttachment?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { screenshot = withContext(Dispatchers.IO) { photoAttachment(context, uri) } }
    }
    val sentWith = remember(model) { model.context.lines() }
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        OutlinedTextField(body, { body = it.take(FeedbackLogic.REPORT_MAX) }, Modifier.fillMaxWidth().testTag("snag.feedback.report.body"),
            label = { Text("What went wrong?") }, minLines = 5,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences))
        val shot = screenshot
        if (shot == null) {
            OutlinedButton({ picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                Modifier.heightIn(min = 48.dp).testTag("snag.feedback.report.screenshot"), shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Filled.Image, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Add a screenshot")
            }
        } else {
            val thumb = remember(shot) { SnagImageLoader.decode(shot.data, 256) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (thumb != null) Image(thumb.asImageBitmap(), "Screenshot", Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                Text("Screenshot added", Modifier.weight(1f).padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyMedium)
                IconButton({ screenshot = null }, enabled = !state.sending) { Icon(Icons.Filled.Cancel, "Remove screenshot", tint = mutedColor) }
            }
        }
        if (sentWith.isNotEmpty()) Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(cardColor).padding(14.dp)
            .testTag("snag.feedback.report.context"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Sent with your report", style = MaterialTheme.typography.labelMedium, color = mutedColor)
            sentWith.forEach { (name, value) -> Text("$name: $value", style = MaterialTheme.typography.bodySmall, color = mutedColor) }
        }
        state.sendError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        SendButton("Send report", enabled = FeedbackLogic.reportOk(body), busy = state.sending, tag = "snag.feedback.report.send") {
            model.reportProblem(body, screenshot)
        }
    }
}

@Composable
private fun SendButton(text: String, enabled: Boolean, busy: Boolean, tag: String, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag), enabled = enabled && !busy, shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = LocalSnagPrimary.current, contentColor = LocalSnagTheme.current.onPrimary)) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(text, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Sent(message: String, onDone: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Icon(Icons.Filled.CheckCircle, null, Modifier.size(48.dp), tint = LocalSnagPrimary.current)
        Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("snag.feedback.sent"))
        TextButton(onDone, Modifier.testTag("snag.feedback.done")) { Text("Done") }
    }
}
