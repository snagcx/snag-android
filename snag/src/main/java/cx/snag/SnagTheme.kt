package cx.snag

import androidx.compose.ui.graphics.Color

/** Messenger appearance. Null values fall back to the dashboard's theme. */
data class SnagTheme(
    val primary: Color? = null,
    val onPrimary: Color = Color.White,
    val cornerRadiusDp: Int = 18,
    /** "light", "dark" or null to follow the dashboard (then the app). */
    val colorScheme: String? = null,
) {
    companion object {
        val FALLBACK_PRIMARY = Color(0xFF4F45E6)
        fun parseHex(s: String?): Color? {
            val h = s?.removePrefix("#") ?: return null
            if (h.length != 6 || !h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
            return Color(0xFF000000 or h.toLong(16))
        }
    }

    internal fun resolvedPrimary(settings: SnagRemoteSettings): Color = primary ?: parseHex(settings.primaryColor) ?: FALLBACK_PRIMARY
}
