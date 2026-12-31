package app.stillwater.android

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import cx.snag.Snag
import cx.snag.SnagTraits

/** "Stillwater", a meditation app with a complete Snag integration. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Snag.handleNotificationIntent(intent) // a tapped Snag push opened the app
        intent.data?.let { Snag.referrals.handle(it) } // invite links (https://snag.cx/r/CODE, …?snag_ref=CODE)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Home() } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Snag.handleNotificationIntent(intent)
        intent.data?.let { Snag.referrals.handle(it) }
    }
}

@Composable
private fun Home() {
    var unread by remember { mutableIntStateOf(Snag.unreadCount) }
    var userId by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(Snag.currentUser?.let { u -> u.userId ?: "Anonymous" } ?: "Connecting…") }
    DisposableEffect(Unit) {
        Snag.onUnreadCountChange = { unread = it }
        Snag.onUserChange = { u -> status = u.userId ?: "Anonymous" }
        onDispose { Snag.onUnreadCountChange = null; Snag.onUserChange = null }
    }
    Column(Modifier.safeDrawingPadding().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Stillwater", style = MaterialTheme.typography.headlineMedium)
        Text("Signed in as: $status", Modifier.testTag("example.status"))
        OutlinedTextField(userId, { userId = it }, label = { Text("User ID") }, modifier = Modifier.fillMaxWidth().testTag("example.userId"))
        Button({ if (userId.isNotBlank()) Snag.identify(userId.trim(), traits = SnagTraits(email = "${userId.trim()}@example.com")) },
            Modifier.fillMaxWidth().testTag("example.identify")) { Text("Log in") }
        BadgedBox(badge = { if (unread > 0) Badge { Text("$unread") } }) {
            Button({ Snag.presentMessenger() }, Modifier.fillMaxWidth().testTag("example.messenger")) { Text("Help & support") }
        }
        OutlinedButton({ Snag.presentHelpCenter() }, Modifier.fillMaxWidth().testTag("example.help")) { Text("Help center") }
        OutlinedButton({ Snag.track("session_completed", mapOf("minutes" to 10)) }, Modifier.fillMaxWidth().testTag("example.track")) { Text("Complete a session") }
        OutlinedButton({ Snag.referrals.presentSheet() }, Modifier.fillMaxWidth().testTag("example.referrals")) { Text("Invite friends") }
        OutlinedButton({ Snag.presentFeedback() }, Modifier.fillMaxWidth().testTag("example.feedback")) { Text("Feedback") }
        OutlinedButton({ Snag.presentCancelFlow { r -> status = "Cancel flow: $r" } }, Modifier.fillMaxWidth().testTag("example.cancel")) { Text("Cancel subscription") }
        OutlinedButton({ Snag.logout() }, Modifier.fillMaxWidth().testTag("example.logout")) { Text("Log out") }
    }
}
