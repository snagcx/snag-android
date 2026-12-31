package cx.snag.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** The largest image response that is read. Anything bigger is not an image for a chat bubble or a message card. */
internal const val MAX_IMAGE_BYTES = 10 * 1024 * 1024

/** All of [input], or null once it turns out to be longer than [max] bytes (whatever its Content-Length said). */
internal fun readCapped(input: InputStream, max: Int): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n < 0) return out.toByteArray()
        if (out.size() + n > max) return null
        out.write(buf, 0, n)
    }
}

/** Tiny remote image loader: HttpURLConnection + BitmapFactory, downsampled and cached in memory. */
internal object SnagImageLoader {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun cached(url: String): Bitmap? = cache.get(url)

    suspend fun load(url: String, maxSide: Int = 1600): Bitmap? {
        cache.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15_000
                conn.readTimeout = 20_000
                val bytes = try {
                    if (conn.responseCode !in 200..299) return@withContext null
                    // The URL comes from the server and the body from wherever it points: never read without a limit.
                    if (conn.contentLengthLong > MAX_IMAGE_BYTES) return@withContext null
                    conn.inputStream.use { readCapped(it, MAX_IMAGE_BYTES) } ?: return@withContext null
                } finally { conn.disconnect() }
                decode(bytes, maxSide)?.also { cache.put(url, it) }
            } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null } // no image, never a crashed app
        }
    }

    /** Decode with a power-of-two sample size so the long side is roughly ≤ [maxSide]. */
    fun decode(bytes: ByteArray, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }
}

/** Shows [url] once loaded; [placeholder] while loading or on failure. */
@Composable
internal fun RemoteImage(
    url: String,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Fit,
    placeholder: @Composable () -> Unit = {},
) {
    val bitmap by produceState(SnagImageLoader.cached(url), url) { if (value == null) value = SnagImageLoader.load(url) }
    val b = bitmap
    if (b != null) {
        Image(b.asImageBitmap(), contentDescription, modifier, contentScale = contentScale)
    } else {
        Box(modifier) { placeholder() }
    }
}
