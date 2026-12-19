package cx.snag.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.min
import cx.snag.imageAspect
import cx.snag.imagePrimaryButtonIndex
import cx.snag.imageShowsCloseButton
import cx.snag.imageTapButtonIndex
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.RadioButtonChecked
import androidx.compose.material.icons.filled.RadioButtonUnchecked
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import cx.snag.InAppOutcome
import cx.snag.Snag
import cx.snag.SnagInAppMessage
import cx.snag.SnagInAppMessage.Format
import cx.snag.SnagOffer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToInt

/** Draws one in-app message per contract §8.3; [finish] is called once, after the exit animation. */
@Composable
internal fun InAppHost(message: SnagInAppMessage, finish: (InAppOutcome) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { visible = true }
    val close: (InAppOutcome) -> Unit = { outcome ->
        if (!closing) {
            closing = true
            visible = false
            scope.launch { delay(250); finish(outcome) }
        }
    }
    val format = message.format
    // A banner's window wraps its content (touches outside reach the app), so it must not fill the screen.
    Box(if (format == Format.BANNER) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
        if (format != Format.BANNER) {
            AnimatedVisibility(visible, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)).clickable(
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onClickLabel = "Dismiss",
                    ) { if (format != Format.FULLSCREEN) close(InAppOutcome.Dismissed) },
                )
            }
        }
        val (enter, exit) = transitions(format)
        AnimatedVisibility(visible, Modifier.align(alignment(format)), enter = enter, exit = exit) {
            when (format) {
                Format.BANNER -> InAppBanner(message, close)
                Format.FULLSCREEN -> InAppFullscreen(message, close)
                Format.CARD -> Sheet { InAppCard(message, close) }
                Format.OFFER -> Sheet {
                    SheetSurface {
                        OfferContent(message.offer ?: SnagOffer.from(JsonObject(emptyMap())), message.title, "No thanks",
                            redeemTag = "snag.inapp.button.0", declineTag = "snag.inapp.close",
                            onRedeemed = { close(InAppOutcome.OfferRedeemed) }, onDecline = { close(InAppOutcome.Dismissed) })
                    }
                }
                Format.SURVEY -> Sheet { SurveySheet(message, close) }
                Format.IMAGE -> Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 20.dp)) { InAppImage(message, close) }
                else -> Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(24.dp)) { InAppModal(message, close) }
            }
        }
    }
}

private fun alignment(f: Format) = when (f) {
    Format.BANNER -> Alignment.TopCenter
    Format.CARD, Format.OFFER, Format.SURVEY -> Alignment.BottomCenter
    else -> Alignment.Center
}

private fun transitions(f: Format): Pair<EnterTransition, ExitTransition> = when (f) {
    Format.BANNER -> (slideInVertically { -it } + fadeIn()) to (slideOutVertically { -it } + fadeOut())
    Format.CARD, Format.OFFER, Format.SURVEY -> (slideInVertically { it } + fadeIn()) to (slideOutVertically { it } + fadeOut())
    else -> (scaleIn(initialScale = 0.92f) + fadeIn()) to (scaleOut(targetScale = 0.92f) + fadeOut())
}

/** Bottom sheet placement: edge insets, keyboard, max width. */
@Composable
private fun Sheet(content: @Composable () -> Unit) {
    Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(12.dp).widthIn(max = 520.dp)) { content() }
}

@Composable
private fun SheetSurface(radius: Dp = 24.dp, content: @Composable () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().shadow(20.dp, RoundedCornerShape(radius)).semantics { paneTitle = "Message" }.testTag("snag.inapp"),
        shape = RoundedCornerShape(radius), color = MaterialTheme.colorScheme.surface,
    ) { content() }
}

@Composable
private fun HeaderImage(url: String?, height: Dp) {
    if (url == null) return
    RemoteImage(url, null, Modifier.fillMaxWidth().height(height), ContentScale.Crop) {
        Box(Modifier.fillMaxSize().background(cardColor))
    }
}

@Composable
private fun CloseButton(modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier.testTag("snag.inapp.close")) {
        Box(Modifier.size(30.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Close, "Close", Modifier.size(16.dp), tint = mutedColor)
        }
    }
}

@Composable
private fun PrimaryButton(label: String, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    val theme = LocalSnagTheme.current
    Button(
        onClick, modifier.fillMaxWidth().heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = LocalSnagPrimary.current, contentColor = theme.onPrimary),
    ) {
        if (busy) { CircularProgressIndicator(Modifier.size(16.dp), color = theme.onPrimary, strokeWidth = 2.dp); Spacer(Modifier.size(8.dp)) }
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun InAppButtons(buttons: List<SnagInAppMessage.Button>, close: (InAppOutcome) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (buttons.isEmpty()) {
            PrimaryButton("OK", Modifier.testTag("snag.inapp.button.0")) { close(InAppOutcome.Dismissed) }
        }
        buttons.forEachIndexed { i, b ->
            if (i == 0) {
                PrimaryButton(b.label.ifEmpty { "OK" }, Modifier.testTag("snag.inapp.button.0")) { close(InAppOutcome.Clicked(0)) }
            } else if (b.label.isNotEmpty()) {
                TextButton({ close(InAppOutcome.Clicked(i)) }, Modifier.fillMaxWidth().testTag("snag.inapp.button.$i")) {
                    Text(b.label, color = mutedColor)
                }
            }
        }
    }
}

@Composable
private fun BoxScope.TopCloseButton(close: (InAppOutcome) -> Unit) =
    CloseButton(Modifier.align(Alignment.TopEnd).padding(4.dp)) { close(InAppOutcome.Dismissed) }

@Composable
private fun InAppModal(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    Surface(
        Modifier.widthIn(max = 400.dp).shadow(24.dp, RoundedCornerShape(20.dp)).semantics { paneTitle = message.title }.testTag("snag.inapp"),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
    ) {
        Box {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                HeaderImage(message.imageUrl, 150.dp)
                Column(Modifier.padding(20.dp).padding(top = if (message.imageUrl == null) 8.dp else 0.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(message.title, Modifier.padding(horizontal = if (message.imageUrl == null) 24.dp else 0.dp),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    if (message.body.isNotEmpty()) {
                        MarkdownText(message.body, color = mutedColor)
                    }
                    Spacer(Modifier.size(4.dp))
                    InAppButtons(message.buttons, close)
                }
            }
            TopCloseButton(close)
        }
    }
}

@Composable
private fun InAppCard(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    SheetSurface(22.dp) {
        Box {
            Column {
                HeaderImage(message.imageUrl, 130.dp)
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(message.title, Modifier.padding(end = if (message.imageUrl == null) 36.dp else 0.dp),
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    if (message.body.isNotEmpty()) MarkdownText(message.body, color = mutedColor)
                    Spacer(Modifier.size(2.dp))
                    InAppButtons(message.buttons, close)
                }
            }
            TopCloseButton(close)
        }
    }
}

@Composable
private fun InAppFullscreen(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    Surface(Modifier.fillMaxSize().semantics { paneTitle = message.title }.testTag("snag.inapp"), color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Column(Modifier.fillMaxSize()) {
                HeaderImage(message.imageUrl, 280.dp)
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Spacer(Modifier.size(12.dp))
                    Text(message.title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    if (message.body.isNotEmpty()) MarkdownText(message.body, color = mutedColor)
                }
                Box(Modifier.padding(24.dp)) { InAppButtons(message.buttons, close) }
            }
            CloseButton(Modifier.align(Alignment.TopEnd).padding(12.dp)) { close(InAppOutcome.Dismissed) }
        }
    }
}

@Composable
private fun InAppBanner(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    var drag by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) { delay(8_000); close(InAppOutcome.Dismissed) }
    val primary = LocalSnagPrimary.current
    val tap = { close(if (message.buttons.isEmpty()) InAppOutcome.Dismissed else InAppOutcome.Clicked(0)) }
    Box(Modifier.windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 10.dp, vertical = 8.dp).widthIn(max = 560.dp)) {
        Surface(
            Modifier.fillMaxWidth()
                .offset { IntOffset(0, minOf(0f, drag).roundToInt()) }
                .shadow(14.dp, RoundedCornerShape(18.dp))
                .draggable(rememberDraggableState { drag += it }, Orientation.Vertical,
                    onDragStopped = { if (drag < -60f) close(InAppOutcome.Dismissed) else drag = 0f })
                .clickable(role = Role.Button, onClick = tap)
                .semantics { customActions = listOf(CustomAccessibilityAction("Dismiss") { close(InAppOutcome.Dismissed); true }) }
                .testTag("snag.inapp"),
            shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Filled.NotificationsActive, null, tint = primary)
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(message.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    if (message.body.isNotEmpty()) Text(message.body, style = MaterialTheme.typography.bodySmall, color = mutedColor, maxLines = 2)
                }
                message.buttons.firstOrNull()?.label?.takeIf { it.isNotEmpty() }?.let {
                    Spacer(Modifier.size(4.dp))
                    Text(it, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = primary)
                }
            }
        }
    }
}

/** Image load state for the image format. */
private sealed class ImageState {
    data object Loading : ImageState()
    data object Failed : ImageState()
    data class Loaded(val bitmap: android.graphics.Bitmap) : ImageState()
}

/** Image-only popup (format `image`): the picture is the message, with a bar of buttons under it. */
@Composable
private fun InAppImage(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    val url = message.imageUrl
    val state by produceState<ImageState>(SnagImageLoader.cached(url ?: "")?.let { ImageState.Loaded(it) } ?: ImageState.Loading, url) {
        if (value is ImageState.Loaded) return@produceState
        value = url?.let { SnagImageLoader.load(it) }?.let { ImageState.Loaded(it) } ?: ImageState.Failed
    }
    val buttons = message.buttons.take(3)
    val tapIndex = imageTapButtonIndex(buttons)
    val primaryIndex = imagePrimaryButtonIndex(buttons)
    val loaded = (state as? ImageState.Loaded)?.bitmap
    val aspect = imageAspect(message.imageWidth, message.imageHeight, loaded?.width, loaded?.height)
    val maxImageHeight = (LocalConfiguration.current.screenHeightDp * 0.7f).dp
    val primary = LocalSnagPrimary.current
    Surface(
        Modifier.widthIn(max = 400.dp).fillMaxWidth().shadow(24.dp, RoundedCornerShape(20.dp))
            .semantics { paneTitle = message.title }.testTag("snag.inapp"),
        shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface,
    ) {
        Column {
            Box {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // Full card width at the image's aspect; taller than the cap → scaled down to fit (letterboxed).
                    val height = min(maxWidth / aspect, maxImageHeight)
                    val tap = tapIndex?.let { i -> Modifier.clickable(role = Role.Button) { close(InAppOutcome.Clicked(i)) } } ?: Modifier
                    Box(
                        Modifier.fillMaxWidth().height(height)
                            .then(tap)
                            .semantics(mergeDescendants = true) { contentDescription = message.title }
                            .testTag("snag.inapp.image"),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (loaded != null) {
                            Image(loaded.asImageBitmap(), null, Modifier.fillMaxSize().clearAndSetSemantics {}, contentScale = ContentScale.Fit)
                        } else {
                            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant).clearAndSetSemantics {},
                                contentAlignment = Alignment.Center) {
                                if (state is ImageState.Failed) {
                                    Text(message.title, Modifier.padding(24.dp), style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                                }
                            }
                        }
                    }
                }
                if (imageShowsCloseButton(buttons)) TopCloseButton(close)
            }
            if (buttons.isNotEmpty()) {
                HorizontalDivider(thickness = 0.5.dp)
                Row(Modifier.fillMaxWidth().height(52.dp)) {
                    buttons.forEachIndexed { i, b ->
                        if (i > 0) VerticalDivider(thickness = 0.5.dp)
                        Box(
                            Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button) { close(InAppOutcome.Clicked(i)) }
                                .testTag("snag.inapp.button.$i"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(b.label.ifEmpty { "OK" }, Modifier.padding(horizontal = 8.dp),
                                color = if (i == primaryIndex) primary else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (i == primaryIndex) FontWeight.SemiBold else FontWeight.Normal,
                                textAlign = TextAlign.Center, maxLines = 2)
                        }
                    }
                }
            }
        }
    }
}

/** Offer card shared by the in-app offer format and the cancel flow. Redeems through Snag.redeem. */
@Composable
internal fun OfferContent(
    offer: SnagOffer,
    fallbackTitle: String,
    declineLabel: String,
    redeemTag: String,
    declineTag: String,
    onRedeemed: () -> Unit,
    onDecline: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val primary = LocalSnagPrimary.current
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(60.dp).clip(CircleShape).background(primary.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.CardGiftcard, null, tint = primary, modifier = Modifier.size(30.dp))
        }
        Text(offer.title.ifEmpty { fallbackTitle.ifEmpty { "A special offer" } }, style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        if (offer.body.isNotEmpty()) Text(offer.body, color = mutedColor, textAlign = TextAlign.Center)
        PriceLine(offer, MaterialTheme.typography.headlineMedium)
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center) }
        PrimaryButton(offer.cta, Modifier.testTag(redeemTag), enabled = !busy, busy = busy) {
            busy = true; error = null
            scope.launch {
                try {
                    if (Snag.redeem(context.findActivity(), offer)) onRedeemed()
                } catch (e: Exception) { error = e.message ?: "Couldn't redeem the offer" }
                busy = false
            }
        }
        TextButton(onDecline, Modifier.testTag(declineTag), enabled = !busy) { Text(declineLabel, color = mutedColor) }
    }
}

@Composable
private fun SurveySheet(message: SnagInAppMessage, close: (InAppOutcome) -> Unit) {
    val survey = message.survey ?: SnagInAppMessage.Survey(SnagInAppMessage.Survey.Kind.NPS, message.title, emptyList(), "Not likely", "Very likely")
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    var comment by rememberSaveable { mutableStateOf("") }
    val primary = LocalSnagPrimary.current
    val theme = LocalSnagTheme.current
    SheetSurface {
        Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Text(survey.question, Modifier.weight(1f).padding(top = 10.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                CloseButton { close(InAppOutcome.Dismissed) }
            }
            if (message.body.isNotEmpty() && message.body != survey.question) Text(message.body, style = MaterialTheme.typography.bodyMedium, color = mutedColor)
            when (survey.kind) {
                SnagInAppMessage.Survey.Kind.NPS -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        (0..10).forEach { n ->
                            val on = picked == n
                            Box(
                                Modifier.weight(1f).heightIn(min = 36.dp).clip(RoundedCornerShape(7.dp))
                                    .background(if (on) primary else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable(role = Role.RadioButton, onClickLabel = "$n out of 10") { picked = n }
                                    .semantics { selected = on }
                                    .testTag("snag.survey.option.$n"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("$n", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold,
                                    color = if (on) theme.onPrimary else MaterialTheme.colorScheme.onSurface)
                            }
                        }
                    }
                    Row {
                        Text(survey.lowLabel, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = mutedColor)
                        Text(survey.highLabel, style = MaterialTheme.typography.labelSmall, color = mutedColor)
                    }
                }
                SnagInAppMessage.Survey.Kind.RATING -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    (1..5).forEach { n ->
                        IconButton({ picked = n }, Modifier.testTag("snag.survey.option.$n")) {
                            Icon(if (n <= (picked ?: 0)) Icons.Filled.Star else Icons.Filled.StarBorder, "$n star${if (n == 1) "" else "s"}",
                                tint = primary, modifier = Modifier.size(32.dp))
                        }
                    }
                }
                SnagInAppMessage.Survey.Kind.CHOICE -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    survey.options.forEachIndexed { i, o ->
                        val on = picked == i
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                                .clickable(role = Role.RadioButton) { picked = i }.semantics { selected = on }
                                .testTag("snag.survey.option.$i").padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(o, Modifier.weight(1f))
                            Icon(if (on) Icons.Filled.RadioButtonChecked else Icons.Filled.RadioButtonUnchecked, null, tint = if (on) primary else mutedColor)
                        }
                    }
                }
            }
            if (picked != null) {
                OutlinedTextField(comment, { comment = it }, Modifier.fillMaxWidth().testTag("snag.survey.comment"),
                    placeholder = { Text("Anything else? (optional)") }, shape = RoundedCornerShape(10.dp))
                PrimaryButton("Send", Modifier.testTag("snag.survey.submit")) {
                    val i = picked ?: return@PrimaryButton
                    val value = if (survey.kind == SnagInAppMessage.Survey.Kind.CHOICE) survey.options.getOrNull(i) ?: i.toString() else i.toString()
                    close(InAppOutcome.Answered(i, value, comment.trim()))
                }
            }
        }
    }
}
