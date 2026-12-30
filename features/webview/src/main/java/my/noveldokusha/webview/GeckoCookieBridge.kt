package my.noveldokusha.webview

import my.noveldokusha.network.GeckoCookieJar
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import timber.log.Timber
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Installs the built-in WebExtension at `assets/gecko-cookie-bridge/` and routes:
 * 1) Native cookie snapshots (`{ "cookies": [...] }`) into [GeckoCookieJar].
 * 2) Passive, read-only DOM Turnstile/challenge probe signals (`{ "type": "dom_challenge_probe", ... }`)
 *    to registered listeners.
 *
 * Security & privacy:
 * - Cookie values and credentials are NEVER logged.
 * - `challenge_probe.js` runs in an isolated WebExtension world; web page scripts cannot access it.
 */
object GeckoCookieBridge {

    const val EXTENSION_URI = "resource://android/assets/gecko-cookie-bridge/"
    const val EXTENSION_ID = "cookie-bridge@novela.app"
    const val NATIVE_APP_ID = "novelaCookieBridge"

    data class DomProbeEvent(
        val detected: Boolean,
        val markers: Set<String>,
        val host: String,
    )

    private val installed = AtomicBoolean(false)
    private val cookieListeners = CopyOnWriteArraySet<() -> Unit>()
    private val domProbeListeners = CopyOnWriteArraySet<(DomProbeEvent) -> Unit>()

    @Volatile
    private var boundCookieJar: GeckoCookieJar? = null

    fun registerCookieListener(listener: () -> Unit) {
        cookieListeners.add(listener)
    }

    fun unregisterCookieListener(listener: () -> Unit) {
        cookieListeners.remove(listener)
    }

    fun registerDomProbeListener(listener: (DomProbeEvent) -> Unit) {
        domProbeListeners.add(listener)
    }

    fun unregisterDomProbeListener(listener: (DomProbeEvent) -> Unit) {
        domProbeListeners.remove(listener)
    }

    fun install(
        runtime: GeckoRuntime,
        cookieJar: GeckoCookieJar,
        onCookiesUpdated: (() -> Unit)? = null,
    ) {
        boundCookieJar = cookieJar
        if (onCookiesUpdated != null) {
            cookieListeners.add(onCookiesUpdated)
        }

        if (!installed.compareAndSet(false, true)) {
            return
        }

        val messageDelegate = object : WebExtension.MessageDelegate {
            override fun onMessage(
                nativeApp: String,
                message: Any,
                sender: WebExtension.MessageSender,
            ): GeckoResult<Any>? {
                if (nativeApp != NATIVE_APP_ID) return null
                val json = message as? JSONObject
                if (json == null) {
                    Timber.d("GeckoCookieBridge.onMessage: ignored non-JSONObject payload (%s)", message.javaClass.simpleName)
                    return null
                }

                when (json.optString("type", "cookies_snapshot")) {
                    "dom_challenge_probe" -> {
                        val detected = json.optBoolean("detected", false)
                        val host = json.optString("host", "")
                        val markersArray = json.optJSONArray("markers")
                        val markers = buildSet {
                            if (markersArray != null) {
                                for (i in 0 until markersArray.length()) {
                                    val m = markersArray.optString(i, "").trim()
                                    if (m.isNotEmpty()) add(m)
                                }
                            }
                        }
                        Timber.d(
                            "GeckoCookieBridge.domProbe: host=%s detected=%s markers=%s",
                            host,
                            detected,
                            markers.joinToString(",")
                        )
                        val event = DomProbeEvent(detected = detected, markers = markers, host = host)
                        domProbeListeners.forEach { listener -> listener(event) }
                        return GeckoResult.fromValue(JSONObject().put("ok", true))
                    }

                    else -> {
                        val cookiesArray = json.optJSONArray("cookies")
                        val cookieCount = cookiesArray?.length() ?: 0
                        val domains = buildSet {
                            if (cookiesArray != null) {
                                for (i in 0 until cookiesArray.length()) {
                                    val domain = cookiesArray.optJSONObject(i)?.optString("domain", "")?.trim()
                                    if (!domain.isNullOrEmpty()) add(domain)
                                }
                            }
                        }
                        // Security: log only metadata (count + domain), never cookie names/values.
                        Timber.d(
                            "GeckoCookieBridge.cookies: reason=%s count=%d domains=%d",
                            json.optString("reason", "unknown"),
                            cookieCount,
                            domains.size
                        )

                        boundCookieJar?.replaceFromExtension(json)
                        cookieListeners.forEach { listener -> listener() }
                        return GeckoResult.fromValue(JSONObject().put("ok", true))
                    }
                }
            }
        }

        runtime.webExtensionController
            .ensureBuiltIn(EXTENSION_URI, EXTENSION_ID)
            .accept(
                { extension ->
                    if (extension != null) {
                        Timber.d(
                            "GeckoCookieBridge.install: ensureBuiltIn succeeded id=%s version=%s",
                            extension.id,
                            extension.metaData.version
                        )
                        extension.setMessageDelegate(messageDelegate, NATIVE_APP_ID)
                    } else {
                        installed.set(false)
                        Timber.w("GeckoCookieBridge.install: ensureBuiltIn returned null extension")
                    }
                },
                { error ->
                    installed.set(false)
                    Timber.e(
                        error,
                        "GeckoCookieBridge.install: ensureBuiltIn failed uri=%s id=%s",
                        EXTENSION_URI,
                        EXTENSION_ID
                    )
                }
            )
    }
}
