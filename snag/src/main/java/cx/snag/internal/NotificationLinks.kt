package cx.snag.internal

/**
 * What to do with the link of a tapped notification. The payload of a tap reaches the app as a plain intent extra,
 * which any app on the device can send, so the link is treated as untrusted input.
 */
internal object NotificationLinks {
    enum class Kind {
        /** Never routed. */
        BLOCKED,
        /** Given to `Snag.onDeepLink` only: there is nothing for the system to open. */
        APP_ONLY,
        /** Given to `Snag.onDeepLink`, then opened with ACTION_VIEW. */
        OPEN,
    }

    /** Schemes that read local data, run script or carry a whole intent: never a notification's destination. */
    private val blocked = setOf("intent", "android-app", "file", "content", "javascript", "vbscript", "data", "blob",
        "about", "jar", "view-source", "chrome", "android.resource")
    private val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")

    /** Schemes a link written into content (a chat message, an article, an attachment) may open. */
    private val content = setOf("https", "http", "mailto")

    /**
     * True when a link in text the SDK renders may be opened. The author of a message chooses the words shown for a
     * link and its target separately, so the target is kept to the web and mail: never another app's deep link, a
     * call, or a local file.
     */
    fun isContentLink(url: String): Boolean {
        val u = url.trim()
        if (u.isEmpty() || u.any { it.isISOControl() }) return false
        return scheme.find(u)?.groupValues?.get(1)?.lowercase() in content
    }

    fun check(url: String): Kind {
        val u = url.trim()
        if (u.isEmpty() || u.any { it.isISOControl() }) return Kind.BLOCKED
        val s = scheme.find(u)?.groupValues?.get(1)?.lowercase() ?: return Kind.APP_ONLY
        return if (s in blocked) Kind.BLOCKED else Kind.OPEN
    }
}
