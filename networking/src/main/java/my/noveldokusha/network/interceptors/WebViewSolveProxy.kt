package my.noveldokusha.network.interceptors

import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import okhttp3.Dns
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class AddressFamily {
    AUTO,
    IPV4_ONLY,
    IPV6_ONLY,
    ;

    companion object {
        fun fromAddress(address: InetAddress?): AddressFamily = when (address) {
            is Inet4Address -> IPV4_ONLY
            is Inet6Address -> IPV6_ONLY
            else -> AUTO
        }
    }
}

/**
 * Tracks the IP address family (`Inet4Address` vs `Inet6Address`) actually used by OkHttp per host,
 * and ensures WebView proxy connections and OkHttp retries agree on the same address family.
 */
object HostAddressFamilyTracker {

    private val hostFamilies = ConcurrentHashMap<String, AddressFamily>()

    fun recordConnected(host: String?, address: InetAddress?) {
        if (host.isNullOrBlank() || address == null) return
        val family = AddressFamily.fromAddress(address)
        if (family != AddressFamily.AUTO) {
            hostFamilies[host.lowercase(Locale.US)] = family
        }
    }

    fun recordFamily(host: String?, family: AddressFamily) {
        if (host.isNullOrBlank()) return
        val key = host.lowercase(Locale.US)
        if (family == AddressFamily.AUTO) {
            hostFamilies.remove(key)
        } else {
            hostFamilies[key] = family
        }
    }

    fun getFamily(host: String?): AddressFamily {
        if (host.isNullOrBlank()) return AddressFamily.AUTO
        val normalized = host.lowercase(Locale.US)
        hostFamilies[normalized]?.let { return it }
        val parts = normalized.split('.')
        for (i in 1 until parts.size - 1) {
            val parent = parts.subList(i, parts.size).joinToString(".")
            hostFamilies[parent]?.let { return it }
        }
        return AddressFamily.AUTO
    }

    /**
     * Filters [dns.lookup] results to [preferredFamily] when matching addresses exist,
     * falling back to the full list so third-party subresources without that family still load.
     */
    fun selectAddresses(
        dns: Dns,
        host: String,
        preferredFamily: AddressFamily,
    ): List<InetAddress> {
        val all = dns.lookup(host)
        if (all.isEmpty() || preferredFamily == AddressFamily.AUTO) return all

        val filtered = when (preferredFamily) {
            AddressFamily.IPV4_ONLY -> all.filterIsInstance<Inet4Address>()
            AddressFamily.IPV6_ONLY -> all.filterIsInstance<Inet6Address>()
            AddressFamily.AUTO -> all
        }
        return if (filtered.isNotEmpty()) filtered else all
    }

    /**
     * Probes reachable addresses from [dns] on [port] to pick a concrete family when none is
     * recorded yet, ensuring WebView and OkHttp converge on the same IP version on dual-stack/VPN.
     */
    fun resolveInitialFamily(
        dns: Dns,
        host: String,
        port: Int = 443,
        connectTimeoutMs: Int = 2_000,
    ): AddressFamily {
        val recorded = getFamily(host)
        if (recorded != AddressFamily.AUTO) return recorded

        val candidates = try {
            dns.lookup(host)
        } catch (_: Exception) {
            return AddressFamily.AUTO
        }
        if (candidates.isEmpty()) return AddressFamily.AUTO

        val hasV4 = candidates.any { it is Inet4Address }
        val hasV6 = candidates.any { it is Inet6Address }
        if (hasV4 && !hasV6) return AddressFamily.IPV4_ONLY
        if (hasV6 && !hasV4) return AddressFamily.IPV6_ONLY

        // Dual-stack: pick first address matching candidates' order that completes TCP connect.
        for (addr in candidates) {
            if (canConnect(addr, port, connectTimeoutMs)) {
                val chosen = AddressFamily.fromAddress(addr)
                recordFamily(host, chosen)
                return chosen
            }
        }
        return AddressFamily.fromAddress(candidates.firstOrNull())
    }

    private fun canConnect(address: InetAddress, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(address, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun clear() {
        hostFamilies.clear()
    }
}

/**
 * OkHttp [Dns] decorator enforcing a pinned [AddressFamily] (or tracker-recorded family) per host.
 */
class FamilyAwareDns(
    private val delegate: Dns,
    private val fixedFamily: AddressFamily? = null,
    private val tracker: HostAddressFamilyTracker = HostAddressFamilyTracker,
    private val ipv4OnlyProvider: () -> Boolean = { false },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val family = when {
            ipv4OnlyProvider() -> AddressFamily.IPV4_ONLY
            fixedFamily != null -> fixedFamily
            else -> tracker.getFamily(hostname)
        }
        return tracker.selectAddresses(delegate, hostname, family)
    }
}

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
 * Lightweight in-process loopback HTTP/CONNECT proxy (Komikku PR #376 style).
 *
 * Binding WebView traffic to this proxy during Cloudflare challenge solving:
 * 1) Forces WebView to use the same DNS resolver ([dns]) and [AddressFamily] as OkHttp,
 * 2) Disables QUIC/HTTP3 (Chromium does not tunnel QUIC over an HTTP CONNECT proxy),
 * 3) Shares the process VPN/routing table so `cf_clearance` binds to the same exit IP.
 */
class WebViewSolveProxyServer(
    private val defaultDns: Dns = Dns.SYSTEM,
    private val connectTimeoutMs: Int = 10_000,
    private val socketReadTimeoutMs: Int = 30_000,
    private val onUpstreamConnected: (host: String, address: InetAddress) -> Unit = { _, _ -> },
) : Closeable {

    private data class HostRoute(
        val dns: Dns,
        val family: AddressFamily,
    )

    private val closed = AtomicBoolean(false)
    private val routesByHost = ConcurrentHashMap<String, HostRoute>()
    @Volatile
    private var defaultFamily: AddressFamily = AddressFamily.AUTO

    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1)), 0), 64)
    }
    val port: Int get() = serverSocket.localPort
    private val acceptedConnections = AtomicLong(0L)
    fun acceptedConnectionsCount(): Long = acceptedConnections.get()

    private val activeSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    private val workerCounter = AtomicInteger(1)
    private val executor: ExecutorService = ThreadPoolExecutor(
        2,
        64,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        { runnable ->
            Thread(runnable, "cf-webview-proxy-${workerCounter.getAndIncrement()}").apply {
                isDaemon = true
            }
        },
        ThreadPoolExecutor.AbortPolicy(),
    )

    init {
        executor.execute { acceptLoop() }
    }

    fun registerHostRoute(host: String, dns: Dns, family: AddressFamily) {
        routesByHost[host.lowercase(Locale.US)] = HostRoute(dns, family)
        defaultFamily = family
    }

    fun unregisterHostRoute(host: String) {
        routesByHost.remove(host.lowercase(Locale.US))
    }

    private fun routeForHost(host: String): HostRoute {
        val normalized = host.lowercase(Locale.US)
        routesByHost[normalized]?.let { return it }
        val parts = normalized.split('.')
        for (i in 1 until parts.size - 1) {
            val parent = parts.subList(i, parts.size).joinToString(".")
            routesByHost[parent]?.let { return it }
        }
        return HostRoute(defaultDns, defaultFamily)
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val clientSocket = try {
                serverSocket.accept()
            } catch (e: IOException) {
                if (!closed.get()) {
                    Timber.e(e, "CF Proxy: acceptLoop terminated unexpectedly on port $port")
                }
                break
            }
            acceptedConnections.incrementAndGet()
            activeSockets.add(clientSocket)
            try {
                executor.execute {
                    try {
                        handleClient(clientSocket)
                    } catch (t: Throwable) {
                        if (!closed.get()) {
                            Timber.e(t, "CF Proxy: unhandled exception in handleClient")
                        }
                    } finally {
                        closeQuietly(clientSocket)
                        activeSockets.remove(clientSocket)
                    }
                }
            } catch (_: RejectedExecutionException) {
                closeQuietly(clientSocket)
                activeSockets.remove(clientSocket)
            }
        }
    }

    private fun handleClient(client: Socket) {
        client.soTimeout = socketReadTimeoutMs
        val clientIn = BufferedInputStream(client.getInputStream())
        val clientOut = client.getOutputStream()

        val headerLines = readHeaderLines(clientIn) ?: return
        if (headerLines.isEmpty()) return

        val requestLine = headerLines.first()
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size < 3) {
            writeSimpleError(clientOut, 400, "Bad Request")
            return
        }

        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]
        val version = parts[2]

        if (method == "CONNECT") {
            val (host, port) = parseHostPort(target, 443) ?: run {
                writeSimpleError(clientOut, 400, "Bad Request")
                return
            }
            handleConnect(host, port, client, clientIn, clientOut)
        } else {
            handlePlainHttp(method, target, version, headerLines.drop(1), client, clientIn, clientOut)
        }
    }

    private fun handleConnect(
        host: String,
        port: Int,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val upstream = connectUpstream(host, port) ?: run {
            writeSimpleError(clientOut, 502, "Bad Gateway")
            return
        }
        activeSockets.add(upstream)
        try {
            clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
            clientOut.flush()

            val done = CountDownLatch(2)
            try {
                executor.execute {
                    try {
                        relay(clientIn, upstream.getOutputStream())
                        try { upstream.shutdownOutput() } catch (_: Exception) {}
                    } finally {
                        done.countDown()
                    }
                }
                executor.execute {
                    try {
                        relay(upstream.getInputStream(), clientOut)
                        try { client.shutdownOutput() } catch (_: Exception) {}
                    } finally {
                        done.countDown()
                    }
                }
            } catch (_: RejectedExecutionException) {
                writeSimpleError(clientOut, 503, "Service Unavailable")
                return
            }
            done.await()
        } catch (_: Exception) {
            // Connection closed or interrupted.
        } finally {
            closeQuietly(upstream)
            activeSockets.remove(upstream)
        }
    }

    private fun handlePlainHttp(
        method: String,
        target: String,
        version: String,
        headers: List<String>,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val parsedUri = try {
            URI(target)
        } catch (_: Exception) {
            null
        }
        val hostHeader = headers.firstOrNull {
            it.startsWith("Host:", ignoreCase = true)
        }?.substringAfter(':')?.trim()

        val (host, port) = when {
            parsedUri != null && !parsedUri.host.isNullOrBlank() -> {
                val p = if (parsedUri.port > 0) parsedUri.port else if (parsedUri.scheme.equals("https", true)) 443 else 80
                parsedUri.host to p
            }
            hostHeader != null -> parseHostPort(hostHeader, 80)
            else -> null
        } ?: run {
            writeSimpleError(clientOut, 400, "Bad Request")
            return
        }

        val originPath = if (parsedUri != null && !parsedUri.host.isNullOrBlank()) {
            val rawPath = parsedUri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
            val rawQuery = parsedUri.rawQuery?.let { "?$it" } ?: ""
            "$rawPath$rawQuery"
        } else {
            target
        }

        val contentLength = headers.firstOrNull {
            it.startsWith("Content-Length:", ignoreCase = true)
        }?.substringAfter(':')?.trim()?.toLongOrNull() ?: 0L

        val upstream = connectUpstream(host, port) ?: run {
            writeSimpleError(clientOut, 502, "Bad Gateway")
            return
        }
        activeSockets.add(upstream)
        try {
            val upOut = upstream.getOutputStream()
            val headerBlock = buildString {
                append("$method $originPath $version\r\n")
                var sawHost = false
                for (line in headers) {
                    val name = line.substringBefore(':').trim().lowercase(Locale.US)
                    if (name == "proxy-connection" || name == "connection") continue
                    if (name == "host") sawHost = true
                    append(line).append("\r\n")
                }
                if (!sawHost) {
                    append("Host: ").append(host).append(if (port != 80) ":$port" else "").append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            upOut.write(headerBlock.toByteArray(StandardCharsets.ISO_8859_1))
            if (contentLength > 0) {
                copyExact(clientIn, upOut, contentLength)
            }
            upOut.flush()

            relay(upstream.getInputStream(), clientOut)
            try { client.shutdownOutput() } catch (_: Exception) {}
        } catch (_: Exception) {
            // Connection closed or reset.
        } finally {
            closeQuietly(upstream)
            activeSockets.remove(upstream)
        }
    }

    private fun connectUpstream(host: String, port: Int): Socket? {
        val route = routeForHost(host)
        val addresses = try {
            HostAddressFamilyTracker.selectAddresses(route.dns, host, route.family)
        } catch (e: Exception) {
            Timber.e(e, "CF Proxy: DNS lookup failed for $host:$port")
            return null
        }

        var lastError: Exception? = null
        for (addr in addresses) {
            val sock = Socket()
            try {
                sock.soTimeout = socketReadTimeoutMs
                sock.connect(InetSocketAddress(addr, port), connectTimeoutMs)
                onUpstreamConnected(host, addr)
                return sock
            } catch (e: Exception) {
                lastError = e
                closeQuietly(sock)
            }
        }
        Timber.e(
            lastError,
            "CF Proxy: connectUpstream failed for $host:$port (family=${route.family}, candidates=${addresses.size})",
        )
        return null
    }

    private fun readHeaderLines(input: InputStream): List<String>? {
        val lines = ArrayList<String>(16)
        var totalBytes = 0
        while (true) {
            val line = readAsciiLine(input) ?: return if (lines.isEmpty()) null else lines
            totalBytes += line.length + 2
            if (totalBytes > 32 * 1024 || lines.size > 128) return null
            if (line.isEmpty()) return lines
            lines.add(line)
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("[")) {
            val endBracket = trimmed.indexOf(']')
            if (endBracket <= 1) return null
            val host = trimmed.substring(1, endBracket)
            val rest = trimmed.substring(endBracket + 1)
            val port = if (rest.startsWith(":")) {
                rest.substring(1).toIntOrNull() ?: return null
            } else {
                defaultPort
            }
            return host to port
        }
        val colon = trimmed.lastIndexOf(':')
        return if (colon > 0 && trimmed.indexOf(':') == colon) {
            val host = trimmed.substring(0, colon)
            val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65535) null else host to port
        } else {
            trimmed to defaultPort
        }
    }

    private fun copyExact(input: InputStream, output: OutputStream, bytes: Long) {
        val buffer = ByteArray(8192)
        var remaining = bytes
        while (remaining > 0) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val n = input.read(buffer, 0, toRead)
            if (n == -1) throw EOFException("Unexpected EOF while forwarding request body")
            output.write(buffer, 0, n)
            remaining -= n
        }
    }

    private fun relay(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        try {
            while (!closed.get()) {
                val n = input.read(buffer)
                if (n <= 0) break
                output.write(buffer, 0, n)
                output.flush()
            }
        } catch (_: IOException) {
            // Stream closed/reset on teardown.
        }
    }

    private fun writeSimpleError(output: OutputStream, code: Int, message: String) {
        try {
            val body = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write(body.toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(closeable: Closeable?) {
        try {
            closeable?.close()
        } catch (_: Exception) {
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(serverSocket)
        synchronized(activeSockets) {
            activeSockets.forEach { closeQuietly(it) }
            activeSockets.clear()
        }
        executor.shutdownNow()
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
