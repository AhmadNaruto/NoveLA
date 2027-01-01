package my.noveldokusha.network.interceptors

import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import okhttp3.Dns
import timber.log.Timber
import java.io.Closeable
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Abstraction over AndroidX `ProxyController` so unit tests can verify proxy lifecycle without WebView.
 */
interface WebViewProxyApplier {
    fun isSupported(): Boolean
    fun setProxyOverride(host: String, port: Int): Boolean
    fun clearProxyOverride()
}

object AndroidXWebViewProxyApplier : WebViewProxyApplier {

    private val callbackExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cf-proxy-ctrl").apply { isDaemon = true }
    }

    override fun isSupported(): Boolean {
        return try {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        } catch (t: Throwable) {
            Timber.d(t, "CF Proxy: WebViewFeature.PROXY_OVERRIDE check failed")
            false
        }
    }

    override fun setProxyOverride(host: String, port: Int): Boolean {
        if (!isSupported()) return false
        return try {
            val config = ProxyConfig.Builder()
                .addProxyRule("$host:$port")
                .build()
            val latch = CountDownLatch(1)
            var applyError: Throwable? = null
            val applyAction = Runnable {
                try {
                    ProxyController.getInstance().setProxyOverride(
                        config,
                        callbackExecutor,
                        Runnable { latch.countDown() },
                    )
                } catch (t: Throwable) {
                    applyError = t
                    Timber.e(t, "CF Proxy: setProxyOverride threw for $host:$port")
                    latch.countDown()
                }
            }
            dispatchToMainIfAvailable(applyAction)
            val completed = latch.await(2, TimeUnit.SECONDS)
            if (!completed) {
                Timber.e("CF Proxy: setProxyOverride timed out waiting for Chromium callback ($host:$port)")
            }
            completed && applyError == null
        } catch (t: Throwable) {
            Timber.e(t, "CF Proxy: failed to set proxy override for $host:$port")
            false
        }
    }

    override fun clearProxyOverride() {
        if (!isSupported()) return
        try {
            val latch = CountDownLatch(1)
            val clearAction = Runnable {
                try {
                    ProxyController.getInstance().clearProxyOverride(
                        callbackExecutor,
                        Runnable { latch.countDown() },
                    )
                } catch (t: Throwable) {
                    Timber.d(t, "CF Proxy: clearProxyOverride threw")
                    latch.countDown()
                }
            }
            dispatchToMainIfAvailable(clearAction)
            latch.await(1500, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            Timber.d(t, "CF Proxy: failed to clear proxy override")
        }
    }

    private fun dispatchToMainIfAvailable(action: Runnable) {
        val mainLooper = try {
            Looper.getMainLooper()
        } catch (_: Throwable) {
            null
        }
        if (mainLooper != null && Looper.myLooper() != mainLooper) {
            Handler(mainLooper).post(action)
        } else {
            action.run()
        }
    }
}

/**
 * Coordinates the shared refcounted [WebViewSolveProxyServer] and [WebViewProxyApplier] across
 * concurrent per-host solves, falling back safely if proxy override is unsupported or an external
 * HTTP/SOCKS system proxy is already configured.
 */
class WebViewSolveProxyManager(
    private val proxyApplier: WebViewProxyApplier = AndroidXWebViewProxyApplier,
    private val externalProxyDetector: (String) -> Boolean = ::hasExternalSystemProxy,
) {

    class SolveSession(
        val effectiveDns: Dns,
        val pinnedFamily: AddressFamily,
        proxyActive: Boolean,
        proxyPort: Int?,
        private val acceptedCountProvider: () -> Long = { 0L },
        private val onFallbackToDirect: () -> Unit = {},
        private val onClose: () -> Unit,
    ) : Closeable {
        @Volatile
        var proxyActive: Boolean = proxyActive
            private set

        @Volatile
        var proxyPort: Int? = proxyPort
            private set

        private val closed = AtomicBoolean(false)

        fun acceptedConnectionsCount(): Long = acceptedCountProvider()

        /**
         * Immediately clears the process-wide WebView proxy override if Chromium failed to connect
         * to the local loopback proxy (e.g. `ERR_PROXY_CONNECTION_FAILED`), allowing direct retry.
         */
        fun fallbackToDirect() {
            if (proxyActive) {
                proxyActive = false
                proxyPort = null
                onFallbackToDirect()
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) {
                onClose()
            }
        }
    }

    private val lock = Any()
    private var refCount = 0
    private var server: WebViewSolveProxyServer? = null

    fun isProxyActive(): Boolean = synchronized(lock) { server != null && refCount > 0 }

    fun clearActiveProxyOnError() {
        synchronized(lock) {
            val activeServer = server
            if (activeServer != null) {
                Timber.e(
                    "CF Proxy: clearing proxy override due to WebView error (port=${activeServer.port}, accepted=${activeServer.acceptedConnectionsCount()})",
                )
                server = null
                try {
                    proxyApplier.clearProxyOverride()
                } finally {
                    activeServer.close()
                }
            }
        }
    }

    fun acquire(
        targetHost: String,
        dns: Dns,
        port: Int = 443,
        preferredFamily: AddressFamily? = null,
    ): SolveSession {
        val family = preferredFamily ?: HostAddressFamilyTracker.resolveInitialFamily(dns, targetHost, port)
        val effectiveDns = FamilyAwareDns(dns, fixedFamily = family.takeIf { it != AddressFamily.AUTO })

        if (externalProxyDetector(targetHost)) {
            Timber.d("CF Proxy: external system proxy active for $targetHost, using fallback direct mode")
            return SolveSession(
                effectiveDns = effectiveDns,
                pinnedFamily = family,
                proxyActive = false,
                proxyPort = null,
                onClose = {},
            )
        }

        if (!proxyApplier.isSupported()) {
            Timber.d("CF Proxy: ProxyController.PROXY_OVERRIDE unsupported, using fallback direct mode")
            return SolveSession(
                effectiveDns = effectiveDns,
                pinnedFamily = family,
                proxyActive = false,
                proxyPort = null,
                onClose = {},
            )
        }

        synchronized(lock) {
            var activeServer = server
            if (activeServer == null) {
                val newServer = WebViewSolveProxyServer(
                    defaultDns = dns,
                    onUpstreamConnected = { host, addr ->
                        if (host.equals(targetHost, ignoreCase = true)) {
                            HostAddressFamilyTracker.recordConnected(host, addr)
                        }
                    },
                )
                val applied = proxyApplier.setProxyOverride("127.0.0.1", newServer.port)
                if (!applied) {
                    newServer.close()
                    Timber.e("CF Proxy: failed to activate ProxyController override, using fallback")
                    return SolveSession(
                        effectiveDns = effectiveDns,
                        pinnedFamily = family,
                        proxyActive = false,
                        proxyPort = null,
                        onClose = {},
                    )
                }
                server = newServer
                activeServer = newServer
            }

            refCount++
            activeServer.registerHostRoute(targetHost, dns, family)
            Timber.d(
                "CF Proxy: activated for $targetHost (port=${activeServer.port}, family=$family, refs=$refCount)"
            )

            return SolveSession(
                effectiveDns = effectiveDns,
                pinnedFamily = family,
                proxyActive = true,
                proxyPort = activeServer.port,
                acceptedCountProvider = { activeServer.acceptedConnectionsCount() },
                onFallbackToDirect = { clearActiveProxyOnError() },
                onClose = { release(targetHost) },
            )
        }
    }

    private fun release(targetHost: String) {
        synchronized(lock) {
            server?.unregisterHostRoute(targetHost)
            if (refCount > 0) refCount--
            if (refCount == 0) {
                val activeServer = server
                server = null
                if (activeServer != null) {
                    try {
                        proxyApplier.clearProxyOverride()
                    } finally {
                        activeServer.close()
                    }
                    Timber.d("CF Proxy: cleared proxy override and stopped server ($targetHost)")
                }
            }
        }
    }

    companion object {
        val default = WebViewSolveProxyManager()

        fun hasExternalSystemProxy(host: String): Boolean {
            return try {
                val proxies = ProxySelector.getDefault()?.select(URI("https://$host")) ?: return false
                proxies.any { it.type() != Proxy.Type.DIRECT }
            } catch (_: Throwable) {
                false
            }
        }
    }
}
