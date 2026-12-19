package cx.snag.internal

import cx.snag.SnagLogLevel

internal object Log {
    @Volatile var level: SnagLogLevel = SnagLogLevel.WARNING
    /** Tests replace this (android.util.Log isn't available on the JVM). */
    @Volatile var sink: (SnagLogLevel, String) -> Unit = { lvl, msg ->
        try {
            when (lvl) {
                SnagLogLevel.DEBUG -> android.util.Log.d("Snag", msg)
                SnagLogLevel.INFO -> android.util.Log.i("Snag", msg)
                SnagLogLevel.WARNING -> android.util.Log.w("Snag", msg)
                else -> android.util.Log.e("Snag", msg)
            }
        } catch (_: Throwable) { println("Snag[$lvl] $msg") }
    }

    private fun emit(l: SnagLogLevel, msg: () -> String) {
        if (level != SnagLogLevel.NONE && l.ordinal >= level.ordinal) sink(l, msg())
    }
    fun d(msg: () -> String) = emit(SnagLogLevel.DEBUG, msg)
    fun i(msg: () -> String) = emit(SnagLogLevel.INFO, msg)
    fun w(msg: () -> String) = emit(SnagLogLevel.WARNING, msg)
    fun e(msg: () -> String) = emit(SnagLogLevel.ERROR, msg)
}
