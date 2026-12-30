package my.noveldokusha.webview

import my.noveldokusha.network.GeckoCookieJar
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.WebExtension
import timber.log.Timber

/**
 * Installs the built-in WebExtension at `assets/gecko-cookie-bridge/` and forwards native
 * cookie snapshots (`{ "cookies": [...] }`) into [GeckoCookieJar].
 *
 * GeckoView does not expose a synchronous `CookieManager` like Android WebView, so a built-in
 * WebExtension using `browser.cookies.onChanged` + periodic polling serves as the bridge to OkHttp.
 */
object GeckoCookieBridge {

    const val EXTENSION_URI = "resource://android/assets/gecko-cookie-bridge/"
    const val EXTENSION_ID = "cookie-bridge@novela.app"
    const val NATIVE_APP_ID = "novelaCookieBridge"

    fun install(
        runtime: GeckoRuntime,
        cookieJar: GeckoCookieJar,
        onCookiesUpdated: (() -> Unit)? = null,
    ) {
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

                val cookiesArray = json.optJSONArray("cookies")
                val cookieCount = cookiesArray?.length() ?: 0
                val domains = buildSet {
                    if (cookiesArray != null) {
                        for (i in 0 until cookieCount) {
                            val domain = cookiesArray.optJSONObject(i)?.optString("domain", "")?.trim()
                            if (!domain.isNullOrEmpty()) add(domain)
                        }
                    }
                }
                Timber.d(
                    "GeckoCookieBridge.onMessage: app=%s reason=%s cookies=%d domains=%s",
                    nativeApp,
                    json.optString("reason", "unknown"),
                    cookieCount,
                    domains.joinToString(", ")
                )

                cookieJar.replaceFromExtension(json)
                onCookiesUpdated?.invoke()
                return GeckoResult.fromValue(JSONObject().put("ok", true))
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
                        Timber.w("GeckoCookieBridge.install: ensureBuiltIn returned null extension")
                    }
                },
                { error ->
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
