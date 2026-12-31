package cx.snag.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cx.snag.ChatItem
import cx.snag.ConversationStore
import cx.snag.DraftAttachment
import cx.snag.MessengerStore
import cx.snag.PendingMessage
import cx.snag.Snag
import cx.snag.SnagAttachment
import cx.snag.SnagAuthorType
import cx.snag.SnagMessage
import cx.snag.SnagOffer
import cx.snag.internal.Log
import cx.snag.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.Duration

@Composable
internal fun ConversationScreen(nav: SnagNavigator, screen: Screen.Conversation, messenger: MessengerStore) {
    val store = remember(screen) { nav.conversationStore(screen) } ?: return
    val state by store.state.collectAsState()
    val mstate by messenger.state.collectAsState()
    val settings = mstate.settings

    LaunchedEffect(store) { if (!screen.loaded) { screen.loaded = true; store.load() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(store, lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_RESUME -> store.setVisible(true)
                Lifecycle.Event.ON_PAUSE -> store.setVisible(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); store.setVisible(false) }
    }

    val title = state.conversation?.subject?.takeIf { it.isNotEmpty() } ?: settings.teamName ?: "Support"
    val needsEmail = settings.requireEmailForAnonymous && (mstate.user?.anonymous ?: true) && mstate.user?.email == null && state.isNew

    SnagScaffold(nav, {}, title = {
        Column {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            if (settings.replyTime != null && state.conversation?.status != "closed") {
                Text("The team ${settings.replyTime}", style = MaterialTheme.typography.labelSmall, color = mutedColor)
            }
        }
    }) { padding ->
        Column(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) {
            MessageList(nav, store, state, Modifier.weight(1f), intro = {
                Column(Modifier.fillMaxWidth().padding(vertical = 40.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Filled.Forum, null, tint = LocalSnagPrimary.current, modifier = Modifier.size(36.dp))
                    Text(settings.greeting ?: "How can we help?", textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                    settings.replyTime?.let { Text("The team $it", style = MaterialTheme.typography.bodySmall, color = mutedColor) }
                }
            })
            if (state.error != null && state.items.isEmpty()) {
                Text(state.error!!, Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall, color = mutedColor)
            }
            if (!mstate.isConnected) {
                Text("Connecting…", Modifier.align(Alignment.CenterHorizontally).padding(bottom = 2.dp),
                    style = MaterialTheme.typography.labelSmall, color = mutedColor)
            }
            if (needsEmail) EmailGate(messenger) else Composer(store)
        }
    }
}

@Composable
private fun MessageList(nav: SnagNavigator, store: ConversationStore, state: ConversationStore.State, modifier: Modifier, intro: @Composable () -> Unit) {
    val items = state.items
    val listState = rememberLazyListState()
    var ready by remember { mutableStateOf(false) }
    val lastKey = items.lastOrNull()?.key
    // Follow new messages at the bottom (not when older ones are prepended).
    val total = (if (state.hasMore) 1 else 0) + (if (state.isNew && items.isEmpty()) 1 else 0) + items.size + (if (state.agentTyping != null) 1 else 0)
    LaunchedEffect(lastKey, state.agentTyping != null) {
        if (total > 0) listState.animateScrollToItem(total - 1)
        if (items.isNotEmpty()) ready = true
    }
    val lastUserId = items.lastOrNull { it is ChatItem.Message && it.message.author.type == SnagAuthorType.USER }?.key

    LazyColumn(modifier.fillMaxWidth(), listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (state.hasMore) {
            item(key = "older") {
                Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                LaunchedEffect(items.firstOrNull()?.key, ready) { if (ready) store.loadOlder() }
            }
        }
        if (state.isNew && items.isEmpty()) item(key = "intro") { intro() }
        itemsIndexed(items, key = { _, it -> it.key }) { index, item ->
            when (item) {
                is ChatItem.Message -> MessageRow(nav, store, state, item.message, items.getOrNull(index - 1), item.key == lastUserId)
                is ChatItem.Pending -> PendingBubble(item.pending, { store.retry(item.pending.id) }, { store.discard(item.pending.id) })
            }
        }
        state.agentTyping?.let { name -> item(key = "typing") { TypingIndicator(name) } }
    }
}

@Composable
private fun MessageRow(nav: SnagNavigator, store: ConversationStore, state: ConversationStore.State, m: SnagMessage, previous: ChatItem?, isLastUser: Boolean) {
    when {
        m.kind == "event" -> Text(m.body, Modifier.fillMaxWidth().padding(vertical = 6.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelMedium, color = mutedColor)
        m.kind == "csat_request" -> CsatCard(state.conversation?.csatRating) { store.rate(it) }
        m.kind == "offer" && m.offer != null -> ChatOfferCard(m.offer!!)
        m.kind == "card" && m.payload.str("card") == "paywall" -> ChatPaywallCard(m.body, m.payload.str("placement"))
        else -> {
            val mine = m.author.type == SnagAuthorType.USER
            val prev = (previous as? ChatItem.Message)?.message
            val showAuthor = !mine && !(prev != null && prev.author.type == m.author.type && prev.author.id == m.author.id &&
                Duration.between(prev.createdAt, m.createdAt).seconds < 300)
            val readAt = state.readByAgentAt
            val seen = mine && isLastUser && (m.readByAgentAt != null || (readAt != null && !readAt.isBefore(m.createdAt)))
            MessageBubble(m, showAuthor, seen) { nav.push(Screen.Article(it)) }
        }
    }
}

@Composable
private fun MessageBubble(m: SnagMessage, showAuthor: Boolean, seen: Boolean, openArticle: (String) -> Unit) {
    val mine = m.author.type == SnagAuthorType.USER
    val theme = LocalSnagTheme.current
    val primary = LocalSnagPrimary.current
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start, verticalAlignment = Alignment.Bottom) {
        if (!mine) {
            if (showAuthor) Avatar(m.author.name ?: "", m.author.type.name.lowercase(), m.author.avatarUrl, 28.dp)
            else Spacer(Modifier.size(28.dp))
            Spacer(Modifier.size(8.dp))
        }
        Column(
            Modifier.widthIn(max = 300.dp).weight(1f, fill = false).semantics(mergeDescendants = true) {}.testTag("snag.message"),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (showAuthor) {
                val name = when (m.author.type) {
                    SnagAuthorType.AI -> m.author.name ?: "AI agent"
                    SnagAuthorType.BOT -> "Bot"
                    else -> m.author.name ?: "Support"
                }
                Text(name, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelSmall, color = mutedColor)
            }
            m.attachments.forEach { AttachmentView(it) }
            if (m.body.isNotEmpty()) {
                Surface(
                    color = if (mine) primary else cardColor,
                    contentColor = if (mine) theme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    shape = RoundedCornerShape(theme.cornerRadiusDp.dp),
                ) {
                    MarkdownText(m.body, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), linkColor = if (mine) theme.onPrimary else primary)
                }
            }
            if (m.sources.isNotEmpty()) {
                Column(Modifier.padding(horizontal = 4.dp)) {
                    Text("Sources", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = mutedColor)
                    m.sources.forEach { s ->
                        Row(Modifier.clickable(role = Role.Button) { openArticle(s.id) }.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Filled.Article, null, tint = primary, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.size(4.dp))
                            Text(s.title, style = MaterialTheme.typography.labelMedium, color = primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Text(context.shortTime(m.createdAt) + if (seen) " · Seen" else "", Modifier.padding(horizontal = 4.dp),
                style = MaterialTheme.typography.labelSmall, color = mutedColor)
        }
    }
}

@Composable
private fun AttachmentView(a: SnagAttachment) {
    val uri = LocalUriHandler.current
    val context = LocalContext.current
    val open = { if (cx.snag.internal.NotificationLinks.isContentLink(a.url)) runCatching { uri.openUri(a.url) } }
    if (a.isImage && a.url.isNotEmpty()) {
        RemoteImage(a.url, "Image ${a.filename}",
            Modifier.widthIn(max = 220.dp).heightIn(max = 260.dp).clip(RoundedCornerShape(14.dp)).clickable { open() },
            ContentScale.Fit) {
            Box(Modifier.size(120.dp, 90.dp).background(cardColor), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
        }
    } else {
        Row(Modifier.clip(RoundedCornerShape(12.dp)).background(cardColor).clickable(role = Role.Button) { open() }.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Description, null, Modifier.size(16.dp))
            Spacer(Modifier.size(6.dp))
            Text("${a.filename} · ${Formatter.formatShortFileSize(context, a.size)}", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun PendingBubble(p: PendingMessage, retry: () -> Unit, discard: () -> Unit) {
    val theme = LocalSnagTheme.current
    val primary = LocalSnagPrimary.current
    val image = remember(p.id) { p.imageData?.let { SnagImageLoader.decode(it, 1024) } }
    Column(Modifier.fillMaxWidth().padding(start = 48.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (image != null) {
            Image(image.asImageBitmap(), "Photo", Modifier.widthIn(max = 220.dp).heightIn(max = 260.dp).clip(RoundedCornerShape(14.dp)).alpha(0.7f))
        } else if (p.fileName != null) {
            Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Filled.Description, null, Modifier.size(14.dp)); Text(p.fileName!!, style = MaterialTheme.typography.labelMedium) }
        }
        if (p.body.isNotEmpty()) {
            Text(p.body, Modifier.clip(RoundedCornerShape(theme.cornerRadiusDp.dp)).background(primary.copy(alpha = 0.6f))
                .padding(horizontal = 12.dp, vertical = 8.dp), color = theme.onPrimary)
        }
        when (p.state) {
            is PendingMessage.State.Sending -> Text("Sending…", style = MaterialTheme.typography.labelSmall, color = mutedColor)
            is PendingMessage.State.Failed -> Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ErrorOutline, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(14.dp))
                Text(" Not sent", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                TextButton(onClick = retry, Modifier.testTag("snag.retry")) { Text("Retry", style = MaterialTheme.typography.labelMedium) }
                TextButton(onClick = discard, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("Delete", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun CsatCard(rated: Int?, rate: (Int) -> Unit) {
    var picked by remember { mutableStateOf<Int?>(null) }
    val value = picked ?: rated
    val primary = LocalSnagPrimary.current
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(cardColor).padding(14.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(if (value == null) "How did we do?" else "Thanks for your feedback", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
        Row {
            (1..5).forEach { i ->
                IconButton(onClick = { picked = i; rate(i) }, enabled = value == null) {
                    Icon(if (i <= (value ?: 0)) Icons.Filled.Star else Icons.Filled.StarBorder, "$i star${if (i == 1) "" else "s"}", tint = primary)
                }
            }
        }
    }
}

@Composable
private fun ChatOfferCard(offer: SnagOffer) {
    val primary = LocalSnagPrimary.current
    val theme = LocalSnagTheme.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var done by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(start = 36.dp).widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp)).background(cardColor).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.CardGiftcard, null, tint = primary, modifier = Modifier.size(14.dp))
            Text(" Offer for you", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = primary)
        }
        Text(offer.title.ifEmpty { "A special offer" }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (offer.body.isNotEmpty()) Text(offer.body, style = MaterialTheme.typography.bodyMedium, color = mutedColor)
        PriceLine(offer, MaterialTheme.typography.titleMedium)
        if (done) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, null, tint = Color(0xFF2E9E4F))
                Text(" Redeemed. Thank you!", color = Color(0xFF2E9E4F), fontWeight = FontWeight.SemiBold)
            }
        } else {
            Button(
                onClick = {
                    busy = true; error = null
                    scope.launch {
                        try { done = Snag.redeem(context.findActivity(), offer) } catch (e: Exception) { error = e.message ?: "Couldn't redeem the offer" }
                        busy = false
                    }
                },
                enabled = !busy, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(11.dp),
                colors = ButtonDefaults.buttonColors(containerColor = primary, contentColor = theme.onPrimary),
            ) {
                if (busy) { CircularProgressIndicator(Modifier.size(16.dp), color = theme.onPrimary, strokeWidth = 2.dp); Spacer(Modifier.size(8.dp)) }
                Text(offer.cta.ifEmpty { "Redeem" }, fontWeight = FontWeight.SemiBold)
            }
            error?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun PriceLine(offer: SnagOffer, style: androidx.compose.ui.text.TextStyle) {
    if (offer.price.isEmpty()) return
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = if (offer.was.isEmpty()) offer.price else "${offer.price}, was ${offer.was}" }) {
        Text(offer.price, style = style, fontWeight = FontWeight.Bold)
        if (offer.was.isNotEmpty()) Text(offer.was, color = mutedColor, textDecoration = TextDecoration.LineThrough)
    }
}

@Composable
private fun ChatPaywallCard(title: String, placement: String?) {
    val primary = LocalSnagPrimary.current
    val theme = LocalSnagTheme.current
    Button(
        onClick = { Snag.onPaywallRequested?.invoke(placement) ?: Log.w { "Paywall card tapped but Snag.onPaywallRequested isn't set" } },
        modifier = Modifier.padding(start = 36.dp),
        colors = ButtonDefaults.buttonColors(containerColor = primary, contentColor = theme.onPrimary),
    ) {
        Icon(Icons.Filled.AutoAwesome, null, Modifier.size(16.dp))
        Spacer(Modifier.size(6.dp))
        Text(title.ifEmpty { "See plans" }, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun TypingIndicator(name: String) {
    val phase by rememberInfiniteTransition(label = "typing").animateFloat(
        0f, (2 * Math.PI).toFloat(), infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart), label = "phase",
    )
    val label = if (name.isEmpty()) "Typing…" else "$name is typing…"
    Row(Modifier.padding(start = 36.dp).semantics(mergeDescendants = true) { contentDescription = label }.testTag("snag.typing"),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clip(CircleShape).background(cardColor).padding(horizontal = 12.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(3) { i ->
                val a = 0.35f + 0.65f * maxOf(0f, kotlin.math.sin(phase + i * 0.9f))
                Box(Modifier.size(6.dp).alpha(a).clip(CircleShape).background(mutedColor))
            }
        }
        if (name.isNotEmpty()) Text("  $label", style = MaterialTheme.typography.labelSmall, color = mutedColor)
    }
}

@Composable
private fun Composer(store: ConversationStore) {
    val primary = LocalSnagPrimary.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember(store) { mutableStateOf(store.draft.value) }
    var attachment by remember(store) { mutableStateOf<DraftAttachment?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch { attachment = withContext(Dispatchers.IO) { photoAttachment(context, uri) } }
    }
    val canSend = text.isNotBlank() || attachment != null
    val send = {
        if (canSend) { store.send(attachment); attachment = null; text = "" }
    }
    Surface(tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            attachment?.let { a ->
                val thumb = remember(a) { SnagImageLoader.decode(a.data, 256) }
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (thumb != null) Image(thumb.asImageBitmap(), null, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
                    else Icon(Icons.Filled.Description, null, Modifier.size(44.dp))
                    Text(a.filename, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    IconButton(onClick = { attachment = null }) { Icon(Icons.Filled.Cancel, "Remove attachment", tint = mutedColor) }
                }
            }
            Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.Bottom) {
                IconButton(onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                    Modifier.testTag("snag.attach")) {
                    Icon(Icons.Filled.Image, "Attach a photo", tint = mutedColor)
                }
                TextField(
                    value = text,
                    onValueChange = { text = it; store.setDraft(it) },
                    modifier = Modifier.weight(1f).testTag("snag.composer"),
                    placeholder = { Text("Message") },
                    maxLines = 5,
                    shape = RoundedCornerShape(22.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                )
                IconButton(onClick = send, enabled = canSend, modifier = Modifier.testTag("snag.send")) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = if (canSend) primary else mutedColor.copy(alpha = 0.5f))
                }
            }
        }
    }
}

@Composable
private fun EmailGate(messenger: MessengerStore) {
    var email by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Surface(tonalElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Get notified by email when we reply", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    email, { email = it }, Modifier.weight(1f).testTag("snag.email.input"),
                    placeholder = { Text("you@example.com") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                )
                TextButton(
                    onClick = {
                        busy = true; error = null
                        messenger.saveEmail(email.trim()) { r -> busy = false; error = r.exceptionOrNull()?.message }
                    },
                    enabled = email.contains("@") && !busy,
                    modifier = Modifier.testTag("snag.email.save"),
                ) { Text("Continue") }
            }
            error?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** Photo picker result → JPEG ≤2048 px on the long side, quality 80 (contract §7.4). */
internal fun photoAttachment(context: Context, uri: Uri): DraftAttachment? = try {
    val maxSide = 2048
    val bitmap: Bitmap? = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val (w, h) = info.size.width to info.size.height
            val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h))
            if (scale < 1f) decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        bytes?.let { SnagImageLoader.decode(it, maxSide) }?.let { b ->
            val scale = minOf(1f, maxSide.toFloat() / maxOf(b.width, b.height))
            if (scale < 1f) Bitmap.createScaledBitmap(b, (b.width * scale).toInt(), (b.height * scale).toInt(), true) else b
        }
    }
    bitmap?.let { b ->
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 80, out)
        DraftAttachment(out.toByteArray(), "photo-${System.currentTimeMillis() / 1000}.jpg", "image/jpeg")
    }
} catch (e: Exception) {
    Log.w { "Couldn't read the photo: ${e.message}" }
    null
}
