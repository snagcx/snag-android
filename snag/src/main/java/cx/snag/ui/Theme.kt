package cx.snag.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import cx.snag.Snag
import cx.snag.SnagRemoteSettings
import cx.snag.SnagTheme
import java.time.Instant
import java.util.Calendar
import java.util.Date

internal val LocalSnagTheme = staticCompositionLocalOf { SnagTheme() }
internal val LocalSnagPrimary = staticCompositionLocalOf { SnagTheme.FALLBACK_PRIMARY }

/** Material theme from [Snag.theme] with dashboard fallbacks (contract §10). */
@Composable
internal fun SnagThemed(settings: SnagRemoteSettings, controlSystemBars: Boolean = false, content: @Composable () -> Unit) {
    val theme = Snag.theme
    val primary = theme.resolvedPrimary(settings)
    val dark = when (theme.colorScheme ?: settings.appearance) {
        "dark" -> true
        "light" -> false
        else -> isSystemInDarkTheme()
    }
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(
        primary = primary, onPrimary = theme.onPrimary,
        primaryContainer = primary.copy(alpha = 0.14f), onPrimaryContainer = primary,
        secondaryContainer = primary.copy(alpha = 0.14f),
    )
    if (controlSystemBars) {
        val view = LocalView.current
        if (!view.isInEditMode) SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalSnagTheme provides theme, LocalSnagPrimary provides primary, content = content)
    }
}

internal fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** Secondary text color. */
internal val mutedColor: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant

/** A tinted surface for cards and agent bubbles. */
internal val cardColor: Color @Composable get() = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)

/** Today → time; this week → weekday; else short date. */
internal fun Context.shortTime(instant: Instant): String {
    val date = Date(instant.toEpochMilli())
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { time = date }
    val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
    val days = (System.currentTimeMillis() - date.time) / 86_400_000L
    return when {
        sameDay -> DateFormat.getTimeFormat(this).format(date)
        days < 7 -> DateFormat.format("EEE", date).toString()
        else -> DateFormat.getDateFormat(this).format(date)
    }
}

/** Markdown emphasis/links stripped, for one-line previews. */
internal fun String.plainText(): String =
    replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1").replace(Regex("""(\*\*|__|\*|_|`)"""), "")

/** Circle with initials (or sparkles for the AI agent), overlaid by the avatar image when there is one. */
@Composable
internal fun Avatar(name: String, kind: String, url: String? = null, size: Dp = 40.dp) {
    val primary = LocalSnagPrimary.current
    Box(
        Modifier.size(size).clip(CircleShape).background(primary.copy(alpha = 0.14f)).clearAndSetSemantics { },
        contentAlignment = Alignment.Center,
    ) {
        if (kind == "ai") {
            Icon(Icons.Filled.AutoAwesome, null, tint = primary, modifier = Modifier.size(size * 0.5f))
        } else {
            val label = name.ifBlank { kind.replaceFirstChar { it.uppercase() } } // e.g. "Bot" when the author has no name
            val initials = label.split(" ").filter { it.isNotEmpty() }.take(2).map { it.first() }.joinToString("").uppercase()
            Text(initials.ifEmpty { "?" }, color = primary, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.38f).sp)
        }
        if (!url.isNullOrEmpty()) RemoteImage(url, null, Modifier.size(size).clip(CircleShape), ContentScale.Crop)
    }
}
