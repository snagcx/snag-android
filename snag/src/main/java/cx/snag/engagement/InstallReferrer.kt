package cx.snag

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Reads the Play Install Referrer (`com.android.installreferrer:installreferrer`, optional like Play Billing).
 * Only constructed when the library is on the classpath.
 */
internal class PlayInstallReferrer(context: Context) : InstallReferrerReader {
    private val context = context.applicationContext

    companion object {
        val available: Boolean = try { Class.forName("com.android.installreferrer.api.InstallReferrerClient"); true } catch (_: Throwable) { false }
    }

    override suspend fun read(): InstallReferrerRead {
        val client = InstallReferrerClient.newBuilder(context).build()
        try {
            return suspendCancellableCoroutine { c ->
                client.startConnection(object : InstallReferrerStateListener {
                    override fun onInstallReferrerSetupFinished(responseCode: Int) {
                        if (!c.isActive) return
                        val result = when (responseCode) {
                            InstallReferrerClient.InstallReferrerResponse.OK ->
                                try { InstallReferrerRead.Value(client.installReferrer.installReferrer) }
                                catch (e: Exception) {
                                    cx.snag.internal.Log.d { "Couldn't read the Install Referrer: ${e.message}" }
                                    InstallReferrerRead.Unavailable
                                }
                            InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED,
                            InstallReferrerClient.InstallReferrerResponse.DEVELOPER_ERROR -> InstallReferrerRead.Unsupported
                            else -> InstallReferrerRead.Unavailable // SERVICE_UNAVAILABLE, SERVICE_DISCONNECTED, PERMISSION_ERROR
                        }
                        c.resume(result)
                    }
                    override fun onInstallReferrerServiceDisconnected() {
                        if (c.isActive) c.resume(InstallReferrerRead.Unavailable)
                    }
                })
            }
        } finally {
            try { client.endConnection() } catch (_: Exception) { }
        }
    }
}
