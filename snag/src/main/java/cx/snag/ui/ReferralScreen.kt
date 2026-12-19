package cx.snag.ui

import android.app.Activity
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CardGiftcard
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cx.snag.ReferralLinks
import cx.snag.Snag
import cx.snag.SnagError
import cx.snag.SnagReferralClaimResult
import cx.snag.SnagReferralInfo
import cx.snag.SnagReferralReward
import cx.snag.SnagReferralSource
import cx.snag.SnagReferrals
import cx.snag.internal.SnagCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Referral sheet state (backend docs/REFERRALS.md §9). Lives across configuration changes. */
internal class ReferralModel(private val core: SnagCore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var loading by mutableStateOf(true); private set
    var info by mutableStateOf<SnagReferralInfo?>(null); private set
    var loadError by mutableStateOf<String?>(null); private set
    var codeInput by mutableStateOf("")
    var claiming by mutableStateOf(false); private set
    var claimMessage by mutableStateOf<String?>(null); private set
    var claimFailed by mutableStateOf(false); private set
    var redeeming by mutableStateOf<String?>(null); private set
    var redeemError by mutableStateOf<String?>(null); private set

    init { load() }

    fun load() {
        loading = info == null
        loadError = null
        scope.launch {
            try {
                val i = core.referrals.info()
                info = i
                i.rewards.filter { it.status == "ready" }.forEach { SnagReferrals.markShown(it) }
            } catch (e: SnagError.Api) {
                // Kill switch: same as the program being off.
                if (e.code == "sdk_disabled") info = OFF else loadError = "Couldn’t load your invites. Please try again."
            } catch (e: Exception) {
                loadError = "Couldn’t load your invites. Check your connection and try again."
            }
            loading = false
        }
    }

    fun claim() {
        val text = codeInput.trim()
        if (text.isEmpty() || claiming) return
        // A pasted invite link works too.
        val code = (ReferralLinks.parse(text) as? ReferralLinks.Link.Claim)?.code ?: text
        claiming = true
        claimMessage = null
        scope.launch {
            try {
                val r = core.referrals.claim(code, SnagReferralSource.MANUAL)
                claimFailed = r.isRejected
                claimMessage = claimMessage(r)
                if (!r.isRejected) { codeInput = ""; load() }
            } catch (e: Exception) {
                claimFailed = true
                claimMessage = "Couldn’t apply the code. Please try again."
            }
            claiming = false
        }
    }

    fun redeem(reward: SnagReferralReward, activity: Activity?) {
        if (redeeming != null) return
        redeeming = reward.id
        redeemError = null
        scope.launch {
            try {
                if (SnagReferrals.redeem(reward, activity)) load()
            } catch (e: Exception) {
                redeemError = (e as? SnagError.Api)?.message ?: "Couldn’t redeem the reward. Please try again."
            }
            redeeming = null
        }
    }

    fun close() = scope.cancel()

    companion object {
        private val OFF = SnagReferralInfo(false, null, null, "", cx.snag.SnagReferralRewardSummary("none", ""),
            cx.snag.SnagReferralRewardSummary("none", ""), 0, 0, null, emptyList())

        fun claimMessage(r: SnagReferralClaimResult): String = when {
            !r.isRejected -> r.reward?.label?.takeIf { it.isNotEmpty() }?.let { "Code applied. You get $it." } ?: "Code applied."
            else -> when (r.rejectReason) {
                "unknown_code" -> "That code doesn’t exist. Check it and try again."
                "self" -> "You can’t use your own code."
                "already_referred" -> "You’ve already used an invite code."
                "not_new" -> "Invite codes are for new users only."
                "program_off" -> "Invites aren’t available right now."
                else -> "That code can’t be used."
            }
        }
    }
}

/**
 * The referral sheet for embedding in your own Compose UI: the user's link and code with Share and Copy, both
 * rewards, invite counts, a "Have an invite code?" field and the user's rewards. `Snag.referrals.presentSheet()` shows
 * the same screen in its own activity.
 */
@Composable
fun SnagReferralScreen(onClose: () -> Unit) {
    val core = Snag.core
    if (core == null) {
        Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            Text("Call Snag.configure(context, appKey) before showing Snag screens.")
        }
        return
    }
    val model = remember { ReferralModel(core) }
    DisposableEffect(model) { onDispose { model.close() } }
    SnagThemed(core.session.settings) { ReferralScreen(model, onClose) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReferralScreen(model: ReferralModel, onClose: () -> Unit) {
    Scaffold(topBar = {
        TopAppBar(title = { Text("Invite friends") }, navigationIcon = {
            IconButton(onClick = onClose, Modifier.testTag("snag.referrals.close")) {
                Icon(Icons.Filled.Close, contentDescription = "Close")
            }
        })
    }) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            val info = model.info
            when {
                info == null && model.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                info == null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(model.loadError ?: "", color = mutedColor, textAlign = TextAlign.Center)
                    TextButton({ model.load() }, Modifier.testTag("snag.referrals.retry")) { Text("Try again") }
                }
                !info.enabled -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Filled.CardGiftcard, null, Modifier.size(48.dp), tint = mutedColor)
                    Text("Invites aren’t available", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() }.testTag("snag.referrals.off"))
                    Text("Check back later.", color = mutedColor, textAlign = TextAlign.Center)
                }
                else -> ReferralContent(model, info)
            }
        }
    }
}

@Composable
private fun ReferralContent(model: ReferralModel, info: SnagReferralInfo) {
    val activity = LocalContext.current.findActivity()
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val primary = LocalSnagPrimary.current
    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Rewards
        val you = info.referrerReward.label.takeIf { info.referrerReward.kind != "none" && it.isNotEmpty() }
        val friend = info.inviteeReward.label.takeIf { info.inviteeReward.kind != "none" && it.isNotEmpty() }
        Text(if (you != null || friend != null) "Share your link. You both get a reward." else "Share your link with friends.",
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
        if (you != null || friend != null) Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            you?.let { RewardLine("You get $it") }
            friend?.let { RewardLine("Your friend gets $it") }
        }

        // Link and code
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(cardColor).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Your invite code", color = mutedColor, style = MaterialTheme.typography.labelMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(info.code ?: "", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 24.sp,
                    letterSpacing = 2.sp, modifier = Modifier.weight(1f).testTag("snag.referrals.code"))
                IconButton({ info.code?.let { clipboard.setText(AnnotatedString(it)); copied = true } }, Modifier.testTag("snag.referrals.copy_code")) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy code")
                }
            }
            info.url?.let { Text(it, color = mutedColor, style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    { activity?.let { SnagReferrals.shareText(info)?.let { text -> SnagReferrals.shareText(it, text) } } },
                    Modifier.weight(1f).heightIn(min = 48.dp).testTag("snag.referrals.share"), shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primary, contentColor = LocalSnagTheme.current.onPrimary),
                ) {
                    Icon(Icons.Filled.Share, null, Modifier.size(18.dp)); Spacer(Modifier.size(8.dp)); Text("Share", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    { (info.url ?: info.code)?.let { clipboard.setText(AnnotatedString(it)); copied = true } },
                    Modifier.weight(1f).heightIn(min = 48.dp).testTag("snag.referrals.copy"), shape = RoundedCornerShape(12.dp),
                ) { Text(if (copied) "Copied" else "Copy link") }
            }
        }

        // Counts
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Count(info.invited, "Invited", Modifier.weight(1f))
            Count(info.qualified, "Qualified", Modifier.weight(1f))
        }

        // Rewards earned
        if (info.rewards.isNotEmpty()) {
            Text("Your rewards", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            info.rewards.forEach { RewardRow(it, model.redeeming == it.id) { model.redeem(it, activity) } }
            model.redeemError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        }

        // Invite code field
        if (info.referredBy == null) {
            Text("Have an invite code?", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(model.codeInput, { model.codeInput = it }, Modifier.weight(1f).testTag("snag.referrals.code_input"),
                    placeholder = { Text("Invite code") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { model.claim() }))
                Button({ model.claim() }, Modifier.heightIn(min = 48.dp).testTag("snag.referrals.apply"),
                    enabled = model.codeInput.isNotBlank() && !model.claiming, shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = primary, contentColor = LocalSnagTheme.current.onPrimary)) {
                    if (model.claiming) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text("Apply")
                }
            }
        }
        model.claimMessage?.let {
            Text(it, color = if (model.claimFailed) MaterialTheme.colorScheme.error else mutedColor, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("snag.referrals.claim_message"))
        }
    }
}

@Composable
private fun RewardLine(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.CardGiftcard, null, Modifier.size(20.dp), tint = LocalSnagPrimary.current)
        Spacer(Modifier.size(10.dp))
        Text(text)
    }
}

@Composable
private fun Count(n: Int, label: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(cardColor).padding(12.dp)) {
        Text(n.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, color = mutedColor, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RewardRow(reward: SnagReferralReward, busy: Boolean, onRedeem: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("snag.referrals.reward.${reward.id}"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(reward.label.ifEmpty { "Reward" }, fontWeight = FontWeight.Medium)
            Text(if (reward.role == "referrer") "For inviting a friend" else "For joining with an invite",
                color = mutedColor, style = MaterialTheme.typography.bodySmall)
        }
        when {
            busy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            reward.isRedeemable -> TextButton(onRedeem, Modifier.testTag("snag.referrals.redeem.${reward.id}")) { Text("Redeem") }
            reward.status == "waiting_for_code" -> Text("On its way", color = mutedColor, style = MaterialTheme.typography.bodySmall)
            reward.status == "redeemed" -> Text("Redeemed", color = mutedColor, style = MaterialTheme.typography.bodySmall)
        }
    }
}
