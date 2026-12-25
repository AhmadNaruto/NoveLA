package my.noveldokusha.network.cloudflare

import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import timber.log.Timber

/**
 * Configures [WebSettings.userAgentString] together with Jetpack [UserAgentMetadata]
 * so `Sec-CH-UA*` Client Hints (including `Critical-CH`) and `navigator.userAgentData`
 * remain consistent with the `User-Agent` header during Cloudflare Turnstile challenges,
 * while removing embedded WebView markers (`; wv)` and `Version/4.0`).
 */
object WebViewUserAgentHelper {

    private val CHROME_VERSION_REGEX = Regex("""Chrome/(\d+)(\.[\d.]+)?""")
    private val GREASE_CHARS = arrayOf(" ", "(", ":", "-", ".", "/", ")", ";", "=", "?", "_")
    private val GREASE_VERSIONS = arrayOf("8", "99", "24")
    private val BRAND_ORDERS = arrayOf(
        intArrayOf(0, 1, 2), intArrayOf(0, 2, 1), intArrayOf(1, 0, 2),
        intArrayOf(1, 2, 0), intArrayOf(2, 0, 1), intArrayOf(2, 1, 0),
    )

    private const val WINDOWS_PLATFORM_VERSION = "19.0.0"
    private const val MACOS_PLATFORM_VERSION = "15.5.0"

    private const val CHROME_PACKAGE = "com.android.chrome"
    private const val SYSTEM_SETTINGS_PACKAGE = "com.android.settings"
    private const val YOUTUBE_FOR_TV_PACKAGE = "com.google.android.youtube.tv"
    private val CHROMIUM_CALLER_CLASSES = setOf(
        "org.chromium.base.buildinfo",
        "org.chromium.base.apkinfo",
    )
    private val CHROMIUM_CALLER_METHODS = setOf("getall", "getpackagename", "<init>")

    /**
     * Removes WebView-only tokens (`; wv)` / `; wv;` / ` wv)` / `Version/4.0 `) while preserving
     * the real Chromium engine version, platform, and `Mobile` marker.
     */
    fun normalize(rawUserAgent: String): String {
        var ua = rawUserAgent
        ua = ua.replace("; wv)", ")")
        ua = ua.replace("; wv;", ";")
        ua = ua.replace(" wv)", ")")
        ua = ua.replace("; wv", "")
        ua = ua.replace("Version/4.0 ", "")
        return ua.trim()
    }

    /** True when [userAgent] still exposes embedded Android WebView tokens. */
    fun looksLikeWebView(userAgent: String): Boolean =
        userAgent.contains("; wv)") ||
            userAgent.contains("; wv;") ||
            userAgent.contains("; wv") ||
            userAgent.contains("Version/4.0")

    /**
     * Builds a desktop UA from the device's own UA so the engine version matches the real WebView.
     */
    fun toDesktop(mobileUserAgent: String): String {
        val normalized = normalize(mobileUserAgent)
        val versionPart = normalized.substringAfter("(KHTML, like Gecko)", "")
            .trim()
            .replace(" Mobile", "")
        if (versionPart.isBlank()) return normalized
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $versionPart"
    }

    fun isDesktopUserAgent(userAgent: String): Boolean =
        userAgent.isNotBlank() && !userAgent.contains("Mobile", ignoreCase = true)

    /**
     * Resolves the effective normalized UA string to apply to a WebView:
     * - Blank or raw system default UA is normalized (stripping `; wv)` and `Version/4.0 `) so the
     *   WebView presents the same shape as mobile Chrome while keeping the real engine version.
     * - In [isBypassMode], non-Chromium or desktop UA presets (Windows/macOS/Firefox/Safari)
     *   are rejected in favor of the normalized device Chromium mobile UA.
     */
    fun resolveEffectiveUserAgent(
        requestedUserAgent: String?,
        systemDefaultUserAgent: String,
        isBypassMode: Boolean,
    ): String {
        val normalizedDefault = normalize(systemDefaultUserAgent)
        val trimmed = requestedUserAgent?.trim().orEmpty()
        if (trimmed.isBlank() || trimmed == systemDefaultUserAgent) {
            return normalizedDefault
        }
        val normalizedRequested = if (looksLikeWebView(trimmed)) normalize(trimmed) else trimmed
        if (isBypassMode && isIncompatibleWithAndroidWebView(normalizedRequested)) {
            return normalizedDefault
        }
        return normalizedRequested
    }

    fun isIncompatibleWithAndroidWebView(userAgent: String): Boolean {
        val isChromium = CHROME_VERSION_REGEX.containsMatchIn(userAgent)
        if (!isChromium) return true
        val isDesktopSpoof = (userAgent.contains("Windows", ignoreCase = true) ||
            userAgent.contains("Macintosh", ignoreCase = true) ||
            userAgent.contains("X11; Linux", ignoreCase = true)) &&
            !userAgent.contains("Android", ignoreCase = true)
        return isDesktopSpoof
    }

    /**
     * Applies [requestedUserAgent] (normalized) to [settings], aligns viewport mode (`useWideViewPort`
     * / `loadWithOverviewMode` enabled ONLY in desktop mode), and sets `UserAgentMetadata` when
     * [WebViewFeature.USER_AGENT_METADATA] is supported so `Sec-CH-UA*` never exposes `Android WebView`.
     *
     * @return the effective User-Agent string actually used by the WebView.
     */
    fun applyToWebView(
        settings: WebSettings,
        requestedUserAgent: String?,
        isBypassMode: Boolean = false,
        desktopModeOverride: Boolean? = null,
    ): String {
        val systemDefaultUa = settings.userAgentString.orEmpty()
        var effectiveUa = resolveEffectiveUserAgent(requestedUserAgent, systemDefaultUa, isBypassMode)
        val useDesktop = desktopModeOverride == true || isDesktopUserAgent(effectiveUa)
        if (desktopModeOverride == true && !isBypassMode && !isDesktopUserAgent(effectiveUa)) {
            effectiveUa = toDesktop(effectiveUa)
        }

        if (effectiveUa.isNotBlank() && settings.userAgentString != effectiveUa) {
            settings.userAgentString = effectiveUa
        }

        // A mobile UA paired with a 980px overview viewport is an inconsistency bot checks flag.
        settings.useWideViewPort = useDesktop
        settings.loadWithOverviewMode = useDesktop

        val metadataSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)
        }.getOrDefault(false)

        if (!metadataSupported) {
            Timber.d("WebViewUA: USER_AGENT_METADATA unsupported; using normalized UA")
            return effectiveUa.ifBlank { systemDefaultUa }
        }

        val currentMetadata = runCatching {
            WebSettingsCompat.getUserAgentMetadata(settings)
        }.getOrNull()

        val formFactorsSupported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA_FORM_FACTORS)
        }.getOrDefault(false)

        val aligned = buildAlignedMetadata(
            current = currentMetadata,
            userAgent = effectiveUa,
            setFormFactors = formFactorsSupported,
        )
        if (aligned != null) {
            runCatching {
                WebSettingsCompat.setUserAgentMetadata(settings, aligned)
            }.onFailure {
                Timber.w(it, "WebViewUA: failed to apply aligned UserAgentMetadata")
            }
        }
        return effectiveUa.ifBlank { systemDefaultUa }
    }

    internal fun buildAlignedMetadata(
        current: UserAgentMetadata?,
        userAgent: String,
        setFormFactors: Boolean = false,
    ): UserAgentMetadata? {
        val match = CHROME_VERSION_REGEX.find(userAgent)
        val major = match?.groupValues?.get(1)
            ?: current?.brandVersionList?.firstOrNull { it.brand == "Chromium" }?.majorVersion
            ?: return null
        val majorInt = major.toIntOrNull() ?: return null
        val extractedFull = major + (match?.groupValues?.get(2)?.ifEmpty { ".0.0.0" } ?: ".0.0.0")

        // Preserve exact build numbers from current WebView metadata if the major matches.
        val currentFull = current?.fullVersion?.takeIf { it.isNotBlank() && it.substringBefore('.') == major }
        val fullVersion = currentFull ?: extractedFull

        val isEdge = userAgent.contains("Edg/") || userAgent.contains("EdgA/")
        val primaryBrand = if (isEdge) "Microsoft Edge" else "Google Chrome"
        val brands = buildBrandList(majorInt, primaryBrand, fullVersion)

        val isMobile = "Mobile" in userAgent
        val builder = if (current != null) {
            UserAgentMetadata.Builder(current)
        } else {
            UserAgentMetadata.Builder()
        }

        builder
            .setBrandVersionList(brands)
            .setFullVersion(fullVersion)
            .setMobile(isMobile)

        when {
            "Windows" in userAgent -> {
                builder.setPlatform("Windows")
                    .setPlatformVersion(WINDOWS_PLATFORM_VERSION)
                    .setArchitecture("x86")
                    .setModel("")
                    .setBitness(64)
            }
            "Macintosh" in userAgent -> {
                builder.setPlatform("macOS")
                    .setPlatformVersion(MACOS_PLATFORM_VERSION)
                    .setArchitecture("arm")
                    .setModel("")
                    .setBitness(64)
            }
            "X11; Linux" in userAgent -> {
                builder.setPlatform("Linux")
                    .setPlatformVersion("")
                    .setArchitecture(if ("aarch64" in userAgent) "arm" else "x86")
                    .setModel("")
                    .setBitness(64)
            }
            "Android" in userAgent -> {
                builder.setPlatform("Android")
            }
        }

        if (setFormFactors) {
            val formFactor = if (isMobile) {
                UserAgentMetadata.FORM_FACTOR_MOBILE
            } else {
                UserAgentMetadata.FORM_FACTOR_DESKTOP
            }
            builder.setFormFactors(listOf(formFactor))
        }

        return builder.build()
    }

    /**
     * Generates the Chromium-standard 3-brand Client Hints list (`GenerateBrandVersionList`),
     * never advertising `"Android WebView"`.
     */
    private fun buildBrandList(
        major: Int,
        primaryBrand: String,
        fullVersion: String,
    ): List<UserAgentMetadata.BrandVersion> {
        val greaseVersion = GREASE_VERSIONS[major % GREASE_VERSIONS.size]
        val first = GREASE_CHARS[major % GREASE_CHARS.size]
        val second = GREASE_CHARS[(major + 1) % GREASE_CHARS.size]
        val greaseBrand = "Not${first}A${second}Brand"
        val order = BRAND_ORDERS[major % BRAND_ORDERS.size]

        val slots = arrayOfNulls<UserAgentMetadata.BrandVersion>(3)
        slots[order[0]] = UserAgentMetadata.BrandVersion.Builder()
            .setBrand(greaseBrand)
            .setMajorVersion(greaseVersion)
            .setFullVersion("$greaseVersion.0.0.0")
            .build()
        slots[order[1]] = UserAgentMetadata.BrandVersion.Builder()
            .setBrand("Chromium")
            .setMajorVersion(major.toString())
            .setFullVersion(fullVersion)
            .build()
        slots[order[2]] = UserAgentMetadata.BrandVersion.Builder()
            .setBrand(primaryBrand)
            .setMajorVersion(major.toString())
            .setFullVersion(fullVersion)
            .build()
        return slots.requireNoNulls().toList()
    }

    /**
     * Returns true ONLY when the current thread's call stack originates from Chromium WebView's
     * package lookup used for the `X-Requested-With` header, preventing spoofing from leaking
     * to unrelated callers.
     */
    fun isChromiumXRequestedWithCall(stackTrace: Array<StackTraceElement>): Boolean =
        stackTrace.any { trace ->
            trace.className.lowercase() in CHROMIUM_CALLER_CLASSES &&
                trace.methodName.lowercase() in CHROMIUM_CALLER_METHODS
        }

    fun spoofedPackageName(context: Context, fallbackPackageName: String): String {
        val pm = context.packageManager
        return runCatching { pm.getPackageInfo(CHROME_PACKAGE, 0).packageName }
            .recoverCatching { pm.getPackageInfo(SYSTEM_SETTINGS_PACKAGE, 0).packageName }
            .recoverCatching { pm.getPackageInfo(YOUTUBE_FOR_TV_PACKAGE, 0).packageName }
            .recoverCatching { WebView.getCurrentWebViewPackage()?.packageName ?: fallbackPackageName }
            .getOrDefault(fallbackPackageName)
    }
}
