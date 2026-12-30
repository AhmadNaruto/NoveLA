package my.noveldokusha.webview

import android.content.Context
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import timber.log.Timber

/**
 * Thread-safe singleton holding the process-wide [GeckoRuntime] bound to the application [Context].
 *
 * GeckoView allows only a single [GeckoRuntime] instance per process. Initializing it once on the
 * application context prevents leaks across Activity recreations and shares cookie/storage state
 * between headless challenge sessions and the interactive [GeckoBrowserActivity].
 */
object GeckoRuntimeHolder {

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Synchronized
    fun get(context: Context): GeckoRuntime {
        runtime?.let { return it }
        val appContext = context.applicationContext
        val settings = GeckoRuntimeSettings.Builder()
            .javaScriptEnabled(true)
            .webManifest(true)
            .consoleOutput(BuildConfig.DEBUG)
            .remoteDebuggingEnabled(BuildConfig.DEBUG)
            .build()
        Timber.d("GeckoRuntimeHolder: creating GeckoRuntime on application context")
        return GeckoRuntime.create(appContext, settings).also { created ->
            runtime = created
        }
    }
}
