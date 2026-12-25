package my.noveldokusha.network.cloudflare

import android.webkit.WebSettings
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import timber.log.Timber

/**
 * Configures [WebSettings.userAgentString] together with Jetpack [UserAgentMetadata]
 * so `Sec-CH-UA*` Client Hints (including `Critical-CH`) and `navigator.userAgentData`
 * remain consistent with the `User-Agent` header during Cloudflare Turnstile challenges.
 */
object WebViewUserAgentHelper {

    private val CHROME_MAJOR = Regex("""Chrome/(\d+)""")

    /**
     * Resolves the effective UA string to apply to a WebView:
     * - In [isBypassMode], non-Chromium or desktop UA presets (Windows/macOS/Firefox/Safari)
     *   are rejected in favor of the device's Chromium mobile UA so Turnstile does not loop on
     *   OS/engine fingerprint mismatches.
     * - Returns `null` when the WebView should keep its unmodified system default UA.
     */
    fun resolveEffectiveUserAgent(
        requestedUserAgent: String?,
        systemDefaultUserAgent: String,
        isBypassMode: Boolean,
    ): String? {
        val trimmed = requestedUserAgent?.trim().orEmpty()
        if (trimmed.isBlank() || trimmed == systemDefaultUserAgent) {
            return null
        }
        if (isBypassMode && isIncompatibleWithAndroidWebView(trimmed)) {
            val strippedDefault = systemDefaultUserAgent.replace("; wv", "")
            return strippedDefault.takeIf { it.isNotBlank() && it != systemDefaultUserAgent }
        }
        return trimmed
    }

    fun isIncompatibleWithAndroidWebView(userAgent: String): Boolean {
        val isChromium = CHROME_MAJOR.containsMatchIn(userAgent)
        if (!isChromium) return true
        val isDesktopSpoof = (userAgent.contains("Windows", ignoreCase = true) ||
            userAgent.contains("Macintosh", ignoreCase = true) ||
            userAgent.contains("X11; Linux", ignoreCase = true)) &&
            !userAgent.contains("Android", ignoreCase = true)
        return isDesktopSpoof
    }

    /**
     * Applies [requestedUserAgent] to [settings] while keeping `User-Agent` and
     * `Sec-CH-UA*` Client Hints aligned.
     *
     * @return the effective User-Agent string actually used by the WebView.
     */
    fun applyToWebView(
        settings: WebSettings,
        requestedUserAgent: String?,
        isBypassMode: Boolean = false,
    ): String {
        val systemDefaultUa = settings.userAgentString.orEmpty()
        val effectiveUa = resolveEffectiveUserAgent(requestedUserAgent, systemDefaultUa, isBypassMode)
            ?: return systemDefaultUa

        val metadataSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)
        }.getOrDefault(false)

        if (!metadataSupported) {
            // Without USER_AGENT_METADATA, calling setUserAgentString() with a string that no
            // longer contains the system default UA drops high-entropy Client Hints and breaks
            // Cloudflare Critical-CH verification. Keep system default if only "; wv" was stripped.
            if (effectiveUa == systemDefaultUa.replace("; wv", "")) {
                Timber.d("WebViewUA: USER_AGENT_METADATA unsupported; keeping system default UA")
                return systemDefaultUa
            }
            settings.userAgentString = effectiveUa
            return effectiveUa
        }

        val currentMetadata = runCatching {
            WebSettingsCompat.getUserAgentMetadata(settings)
        }.getOrNull()

        settings.userAgentString = effectiveUa

        val aligned = buildAlignedMetadata(currentMetadata, effectiveUa)
        if (aligned != null) {
            runCatching {
                WebSettingsCompat.setUserAgentMetadata(settings, aligned)
            }.onFailure {
                Timber.w(it, "WebViewUA: failed to apply aligned UserAgentMetadata")
            }
        }
        return effectiveUa
    }

    internal fun buildAlignedMetadata(
        current: UserAgentMetadata?,
        userAgent: String,
    ): UserAgentMetadata? {
        val major = CHROME_MAJOR.find(userAgent)?.groupValues?.get(1)
            ?: current?.brandVersionList?.firstOrNull { it.brand == "Chromium" }?.majorVersion
            ?: return null

        val isWebViewBrand = userAgent.contains("; wv")
        val isEdge = userAgent.contains("Edg/") || userAgent.contains("EdgA/")
        val primaryBrand = when {
            isWebViewBrand -> "Android WebView"
            isEdge -> "Microsoft Edge"
            else -> "Google Chrome"
        }

        val currentFull = current?.fullVersion?.takeIf { it.isNotBlank() && it.startsWith("$major.") }
        val fullVersion = currentFull ?: "$major.0.0.0"

        val brands = buildBrandList(current?.brandVersionList.orEmpty(), primaryBrand, major, fullVersion)
        val platform = when {
            userAgent.contains("Android", ignoreCase = true) -> "Android"
            userAgent.contains("Windows", ignoreCase = true) -> "Windows"
            userAgent.contains("Macintosh", ignoreCase = true) -> "macOS"
            userAgent.contains("Linux", ignoreCase = true) -> "Linux"
            else -> current?.platform ?: "Android"
        }
        val isMobile = userAgent.contains("Mobile", ignoreCase = true)

        val builder = if (current != null) {
            UserAgentMetadata.Builder(current)
        } else {
            UserAgentMetadata.Builder()
        }
        return builder
            .setBrandVersionList(brands)
            .setFullVersion(fullVersion)
            .setPlatform(platform)
            .setMobile(isMobile)
            .build()
    }

    private fun buildBrandList(
        existing: List<UserAgentMetadata.BrandVersion>,
        primaryBrand: String,
        major: String,
        fullVersion: String,
    ): List<UserAgentMetadata.BrandVersion> {
        if (existing.isEmpty()) {
            return listOf(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Not;A=Brand")
                    .setMajorVersion("8")
                    .setFullVersion("8.0.0.0")
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium")
                    .setMajorVersion(major)
                    .setFullVersion(fullVersion)
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(primaryBrand)
                    .setMajorVersion(major)
                    .setFullVersion(fullVersion)
                    .build(),
            )
        }

        var hasPrimary = false
        var hasChromium = false
        val mapped = existing.map { bv ->
            when (bv.brand) {
                "Android WebView", "Google Chrome", "Microsoft Edge" -> {
                    hasPrimary = true
                    val bvFull = bv.fullVersion.takeIf { it.startsWith("$major.") } ?: fullVersion
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(primaryBrand)
                        .setMajorVersion(major)
                        .setFullVersion(bvFull)
                        .build()
                }
                "Chromium" -> {
                    hasChromium = true
                    val bvFull = bv.fullVersion.takeIf { it.startsWith("$major.") } ?: fullVersion
                    UserAgentMetadata.BrandVersion.Builder()
                        .setBrand("Chromium")
                        .setMajorVersion(major)
                        .setFullVersion(bvFull)
                        .build()
                }
                else -> bv
            }
        }.toMutableList()

        if (!hasChromium) {
            mapped.add(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium")
                    .setMajorVersion(major)
                    .setFullVersion(fullVersion)
                    .build()
            )
        }
        if (!hasPrimary) {
            mapped.add(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(primaryBrand)
                    .setMajorVersion(major)
                    .setFullVersion(fullVersion)
                    .build()
            )
        }
        return mapped
    }
}
