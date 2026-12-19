package cx.snag.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.WavingHand
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import cx.snag.SnagCancelFlow
import cx.snag.SnagCancelFlowResult
import cx.snag.SnagCancelResponse
import cx.snag.SnagOffer
import cx.snag.internal.SnagCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Cancel flow state machine (contract §9.3). Lives across configuration changes. */
internal class CancelFlowModel(private val core: SnagCore) {
    sealed class Step {
        data object Loading : Step()
        data object Reasons : Step()
        data class Offer(val offer: SnagOffer) : Step()
        data object Pause : Step()
        data class Article(val screen: Screen.Article) : Step()
        data object Goodbye : Step()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var step by mutableStateOf<Step>(Step.Loading); private set
    var flow by mutableStateOf<SnagCancelFlow?>(null); private set
    var picked by mutableStateOf<String?>(null)
    var comment by mutableStateOf("")
    var busy by mutableStateOf(false); private set
    var error by mutableStateOf<String?>(null); private set
    /** Product of the offer shown, for the Play subscription deep link. */
    var productId: String? = null; private set
    private var responseId: Int? = null

    init {
        scope.launch {
            try {
                val f = core.cancelFlow()
                if (f.enabled && f.reasons.isNotEmpty()) { flow = f; step = Step.Reasons } else step = Step.Goodbye
            } catch (_: Exception) {
                step = Step.Goodbye // never block cancellation
            }
        }
    }

    /** POST the reason; [onChat] ends the flow with Chatting. */
    fun submit(onChat: (String?) -> Unit) {
        val key = picked ?: return
        busy = true
        error = null
        scope.launch {
            try {
                val (id, response) = core.submitCancelReason(key, comment.trim())
                responseId = id
                when (response) {
                    is SnagCancelResponse.Offer -> { productId = response.offer.productId.ifEmpty { null }; step = Step.Offer(response.offer) }
                    SnagCancelResponse.Pause -> step = Step.Pause
                    is SnagCancelResponse.Chat -> onChat(response.conversationId)
                    is SnagCancelResponse.Article -> step = response.id?.let { Step.Article(Screen.Article(it)) } ?: Step.Goodbye
                    SnagCancelResponse.None -> step = Step.Goodbye
                }
            } catch (e: Exception) {
                error = e.message ?: "Something went wrong. Please try again."
            }
            busy = false
        }
    }

    fun decline() { outcome(false); step = Step.Goodbye }

    /** Sent at most once per response. */
    fun outcome(accepted: Boolean) {
        val id = responseId ?: return
        responseId = null
        core.scope.launch { core.cancelOutcome(id, accepted) }
    }

    fun close() = scope.cancel()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CancelFlowScreen(
    model: CancelFlowModel,
    done: (SnagCancelFlowResult) -> Unit,
    onChat: (String?) -> Unit,
    manageSubscription: () -> Unit,
) {
    Scaffold(topBar = {
        TopAppBar(title = {}, navigationIcon = {
            TextButton({ done(SnagCancelFlowResult.DISMISSED) }, Modifier.testTag("snag.cancel.close")) { Text("Close") }
        })
    }) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            when (val step = model.step) {
                CancelFlowModel.Step.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                CancelFlowModel.Step.Reasons -> Reasons(model, onChat)
                is CancelFlowModel.Step.Offer -> Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    OfferContent(step.offer, "A special offer", "No thanks, continue to cancel",
                        redeemTag = "snag.cancel.redeem", declineTag = "snag.cancel.decline",
                        onRedeemed = { done(SnagCancelFlowResult.SAVED) }, onDecline = { model.decline() })
                }
                CancelFlowModel.Step.Pause -> Centered(
                    icon = { Icon(Icons.Filled.PauseCircle, null, Modifier.size(56.dp), tint = LocalSnagPrimary.current) },
                    title = "Pause instead?",
                    body = "Keep everything you've built and take a break. Your plan resumes on its own.",
                ) {
                    PrimaryAction("Pause my plan", "snag.cancel.pause") { model.outcome(true); done(SnagCancelFlowResult.PAUSED) }
                    ContinueToCancel(model)
                }
                is CancelFlowModel.Step.Article -> Column(Modifier.fillMaxSize()) {
                    ArticleContent(step.screen, Modifier.weight(1f), messageUs = null)
                    Surface(tonalElevation = 2.dp) { Box(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp)) { ContinueToCancel(model) } }
                }
                CancelFlowModel.Step.Goodbye -> Centered(
                    icon = { Icon(Icons.Filled.WavingHand, null, Modifier.size(52.dp), tint = LocalSnagPrimary.current) },
                    title = "Sorry to see you go",
                    body = "You can cancel in your Google Play subscription settings. You keep access until the end of the period you've paid for.",
                ) {
                    PrimaryAction("Manage subscription", "snag.cancel.manage", manageSubscription)
                    TextButton({ done(SnagCancelFlowResult.DISMISSED) }, Modifier.fillMaxWidth().testTag("snag.cancel.nevermind")) {
                        Text("Never mind", color = mutedColor)
                    }
                }
            }
        }
    }
}

@Composable
private fun Reasons(model: CancelFlowModel, onChat: (String?) -> Unit) {
    val flow = model.flow ?: return
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(PaddingValues(20.dp)),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(flow.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        if (flow.subtitle.isNotEmpty()) Text(flow.subtitle, color = mutedColor)
        Spacer(Modifier.size(8.dp))
        Column(Modifier.selectableGroup()) {
            flow.reasons.forEach { r ->
                val on = model.picked == r.key
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .selectable(on, role = Role.RadioButton) { model.picked = r.key }
                        .testTag("snag.cancel.reason.${r.key}").padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = on, onClick = null)
                    Spacer(Modifier.size(12.dp))
                    Text(r.label)
                }
            }
        }
        if (model.picked != null) {
            OutlinedTextField(model.comment, { model.comment = it }, Modifier.fillMaxWidth().testTag("snag.cancel.comment"),
                label = { Text("Anything else? (optional)") }, placeholder = { Text("Tell us more") }, minLines = 2)
        }
        model.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Spacer(Modifier.size(8.dp))
        Button(
            { model.submit(onChat) }, Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("snag.cancel.continue"),
            enabled = model.picked != null && !model.busy, shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = LocalSnagPrimary.current, contentColor = LocalSnagTheme.current.onPrimary),
        ) {
            if (model.busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Continue", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun Centered(icon: @Composable () -> Unit, title: String, body: String, actions: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Spacer(Modifier.size(48.dp))
        icon()
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            modifier = Modifier.semantics { heading() })
        Text(body, color = mutedColor, textAlign = TextAlign.Center)
        Spacer(Modifier.size(32.dp))
        actions()
    }
}

@Composable
private fun PrimaryAction(label: String, tag: String, onClick: () -> Unit) {
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag(tag), shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = LocalSnagPrimary.current, contentColor = LocalSnagTheme.current.onPrimary)) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ContinueToCancel(model: CancelFlowModel) {
    TextButton({ model.decline() }, Modifier.fillMaxWidth().testTag("snag.cancel.decline")) { Text("Continue to cancel", color = mutedColor) }
}
