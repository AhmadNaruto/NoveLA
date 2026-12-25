package my.noveldokusha.network.cloudflare

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import okhttp3.Dns
import okhttp3.Interceptor
import timber.log.Timber
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Keeps WebViews reaching sites over the same IP address family as OkHttp while a WebView
 * capable of solving a Cloudflare challenge is active (adapted from Anikku PR #376).
 *
 * Cloudflare binds `cf_clearance` to the client's IP address. On dual-stack (IPv4 + IPv6) networks,
 * WebView (including HTTP/3 QUIC) and OkHttp can pick different address families unless pinned.
 * Routing HTTPS WebView traffic through a local HTTP CONNECT tunnel:
 * 1. Connects upstream using OkHttp's configured [Dns] and last-used IP address family;
 * 2. Prevents Chromium from using direct QUIC while active (TLS stays end-to-end Chromium);
 * 3. Respects existing system/user proxies without overriding them.
 */
object WebViewProxy {

    private const val READY_TIMEOUT_MS = 5_000L
    private const val TUNNEL_GRACE_MS = 30_000L
    private const val MAX_RECORDED_HOSTS = 256

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { mainHandler.post(it) }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var dnsProvider: (() -> Dns)? = null

    // Only touched on the main thread
    private val holders = mutableSetOf<Holder>()
    private var server: TunnelServer? = null
    private var isReady = false

    private val okHttpAddresses: MutableMap<String, InetAddress> = Collections.synchronizedMap(
        object : LinkedHashMap<String, InetAddress>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, InetAddress>?) =
                size > MAX_RECORDED_HOSTS
        },
    )

    fun configure(context: Context, dns: () -> Dns) {
        appContext = context.applicationContext
        dnsProvider = dns
    }

    /**
     * Network interceptor that records the IP address of each direct connection OkHttp makes
     * so [TunnelServer] picks the matching address family for WebView.
     */
    val okHttpAddressRecorder = Interceptor { chain ->
        val route = chain.connection()?.route()
        val address = route?.socketAddress?.address
        if (route?.proxy?.type() == Proxy.Type.DIRECT && address != null) {
            okHttpAddresses[chain.request().url.host] = address
        }
        chain.proceed(chain.request())
    }

    fun acquire(onReady: () -> Unit): Closeable {
        val holder = Holder(onReady)
        runOnMain {
            if (holder.isClosed) return@runOnMain
            holders += holder
            if (holders.size == 1) start()
            if (isReady) holder.notifyReady()
            mainHandler.postDelayed({ holder.notifyReady() }, READY_TIMEOUT_MS)
        }
        return holder
    }

    fun acquireBlocking(): Closeable {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Timber.w("WebViewProxy: acquireBlocking called on main thread, skipping wait")
            return acquire {}
        }
        val latch = CountDownLatch(1)
        val holder = acquire { latch.countDown() }
        try {
            latch.await(READY_TIMEOUT_MS + 1_000L, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            holder.close()
            throw e
        }
        return holder
    }

    private fun release(holder: Holder) {
        if (holders.remove(holder) && holders.isEmpty()) stop()
    }

    private fun start() {
        isReady = false
        val isSupported = try {
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        } catch (e: Throwable) {
            Timber.e(e, "WebViewProxy: failed to check PROXY_OVERRIDE support")
            false
        }
        if (!isSupported || hasSystemProxy()) {
            markReady()
            return
        }

        val dnsLookup = dnsProvider ?: { Dns.SYSTEM }
        val server = try {
            TunnelServer(
                dns = dnsLookup,
                okHttpAddress = okHttpAddresses::get,
            )
        } catch (e: Exception) {
            Timber.e(e, "WebViewProxy: failed to start TunnelServer")
            markReady()
            return
        }
        this.server = server

        val config = ProxyConfig.Builder()
            .addProxyRule(server.address, ProxyConfig.MATCH_HTTPS)
            .build()
        try {
            ProxyController.getInstance().setProxyOverride(config, mainExecutor) {
                if (this.server === server) markReady()
            }
        } catch (e: Exception) {
            Timber.e(e, "WebViewProxy: failed to set proxy override")
            this.server = null
            server.close()
            markReady()
        }
    }

    private fun stop() {
        isReady = false
        val server = server ?: return
        this.server = null
        try {
            ProxyController.getInstance().clearProxyOverride(mainExecutor) {
                server.stopAccepting()
                mainHandler.postDelayed({ server.close() }, TUNNEL_GRACE_MS)
            }
        } catch (e: Exception) {
            Timber.e(e, "WebViewProxy: failed to clear proxy override")
            server.close()
        }
    }

    private fun hasSystemProxy(): Boolean = try {
        val networkProxy = appContext
            ?.getSystemService(ConnectivityManager::class.java)
            ?.defaultProxy
        val hasNetworkProxy = networkProxy != null &&
            (!networkProxy.host.isNullOrEmpty() || networkProxy.pacFileUrl != Uri.EMPTY)
        hasNetworkProxy ||
            ProxySelector.getDefault()?.select(URI("https://example.com"))
                .orEmpty()
                .any { it.type() != Proxy.Type.DIRECT }
    } catch (e: Exception) {
        Timber.e(e, "WebViewProxy: failed to check system proxy")
        false
    }

    private fun markReady() {
        isReady = true
        holders.toList().forEach { it.notifyReady() }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private class Holder(private val onReady: () -> Unit) : Closeable {
        private val closed = AtomicBoolean(false)
        val isClosed get() = closed.get()
        private var isNotified = false

        fun notifyReady() {
            if (isNotified || isClosed) return
            isNotified = true
            onReady()
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runOnMain { release(this) }
        }
    }
}

/**
 * Minimal loopback HTTP CONNECT relay so WebView HTTPS traffic goes over TCP using OkHttp's
 * resolved IP family (bypassing QUIC and avoiding dual-stack IP mismatches).
 */
internal class TunnelServer(
    private val dns: () -> Dns,
    private val okHttpAddress: (host: String) -> InetAddress?,
    private val isAllowedTarget: (InetAddress) -> Boolean = { !it.isOnDevice() },
) : Closeable {

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName(LOOPBACK))
    private val sockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "WebViewProxy").apply { isDaemon = true }
    }

    val address: String = "$LOOPBACK:${serverSocket.localPort}"

    init {
        executor.execute(::acceptLoop)
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            try {
                executor.execute { handle(client) }
            } catch (_: Exception) {
                client.closeQuietly()
                break
            }
        }
    }

    private fun handle(client: Socket) {
        sockets += client
        var upstream: Socket? = null
        try {
            client.soTimeout = HEADER_TIMEOUT_MS
            val (host, port) = client.getInputStream().readConnectTarget() ?: run {
                client.reply("405 Method Not Allowed")
                client.closeTracked()
                return
            }

            val addresses = resolve(host) ?: run {
                client.reply("502 Bad Gateway")
                client.closeTracked()
                return
            }
            val allowed = addresses.filter(isAllowedTarget)
            if (allowed.isEmpty()) {
                client.reply("403 Forbidden")
                client.closeTracked()
                return
            }
            val remote = connect(allowed, port) ?: run {
                client.reply("502 Bad Gateway")
                client.closeTracked()
                return
            }
            upstream = remote
            sockets += remote

            client.reply("200 Connection established")
            client.soTimeout = 0
            client.tcpNoDelay = true

            val tunnel = Tunnel(client, remote)
            executor.execute { tunnel.relay(remote, client) }
            tunnel.relay(client, remote)
        } catch (_: Exception) {
            client.closeTracked()
            upstream?.closeTracked()
        }
    }

    private fun resolve(host: String): List<InetAddress>? = try {
        if (host.contains(':') || IPV4_REGEX.matches(host)) {
            listOf(InetAddress.getByName(host))
        } else {
            dns().lookup(host).orderLikeOkHttp(okHttpAddress(host))
        }
    } catch (_: Exception) {
        null
    }

    private fun connect(addresses: List<InetAddress>, port: Int): Socket? {
        addresses.forEachIndexed { index, address ->
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                val timeout = if (index < addresses.lastIndex) FALLBACK_CONNECT_TIMEOUT_MS else CONNECT_TIMEOUT_MS
                socket.connect(InetSocketAddress(address, port), timeout)
                return socket
            } catch (_: IOException) {
                socket.closeQuietly()
            }
        }
        return null
    }

    private inner class Tunnel(private val client: Socket, private val upstream: Socket) {
        private val finished = AtomicInteger(0)

        fun relay(from: Socket, to: Socket) {
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
                to.shutdownOutput()
                if (finished.incrementAndGet() == 2) closeBoth()
            } catch (_: IOException) {
                closeBoth()
            }
        }

        private fun closeBoth() {
            client.closeTracked()
            upstream.closeTracked()
        }
    }

    private fun Socket.reply(status: String) {
        getOutputStream().apply {
            write("HTTP/1.1 $status\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            flush()
        }
    }

    private fun Socket.closeTracked() {
        sockets -= this
        closeQuietly()
    }

    fun stopAccepting() {
        serverSocket.closeQuietly()
    }

    override fun close() {
        serverSocket.closeQuietly()
        sockets.forEach { it.closeQuietly() }
        sockets.clear()
        executor.shutdown()
    }

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        private const val HEADER_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val FALLBACK_CONNECT_TIMEOUT_MS = 3_000
        private const val MAX_HEADER_SIZE = 16 * 1024
        private const val BUFFER_SIZE = 16 * 1024
        private val IPV4_REGEX = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        private fun InputStream.readConnectTarget(): Pair<String, Int>? {
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) {
                val byte = read()
                if (byte < 0 || head.length >= MAX_HEADER_SIZE) return null
                head.append(byte.toChar())
            }

            val parts = head.substring(0, head.indexOf("\r\n")).split(' ')
            if (parts.size != 3 || parts[0] != "CONNECT") return null

            val authority = parts[1]
            val separator = authority.lastIndexOf(':')
            if (separator <= 0) return null
            val host = authority.substring(0, separator).removePrefix("[").removeSuffix("]")
            val port = authority.substring(separator + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }

        private fun InetAddress.isOnDevice() =
            isLoopbackAddress || isAnyLocalAddress || isLinkLocalAddress || isMulticastAddress

        private fun Closeable.closeQuietly() {
            try {
                close()
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * Orders resolved addresses so the connection prefers the IP address family OkHttp last used
 * for the host, falling back to interleaved IPv6/IPv4 order when no prior connection is recorded.
 */
internal fun List<InetAddress>.orderLikeOkHttp(okHttpAddress: InetAddress?): List<InetAddress> {
    val (ipv6, ipv4) = partition { it is Inet6Address }
    val interleaved = buildList(size) {
        for (index in 0 until maxOf(ipv6.size, ipv4.size)) {
            ipv6.getOrNull(index)?.let(::add)
            ipv4.getOrNull(index)?.let(::add)
        }
    }
    if (okHttpAddress == null) return interleaved
    val isOkHttpIpv6 = okHttpAddress is Inet6Address
    return interleaved.sortedWith(
        compareBy({ it is Inet6Address != isOkHttpIpv6 }, { it != okHttpAddress }),
    )
}
