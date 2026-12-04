package com.hearport.android

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress

internal const val DEFAULT_PORT = 52137
internal enum class RouteMode { Automatic, Network, Usb }
internal enum class Path { Network, Usb }
internal enum class TransportMode { Datagram, Reliable }

internal data class Computer(
    val name: String,
    val host: String,
    val port: Int = DEFAULT_PORT,
    val identity: String? = null,
) {
    fun address(): InetSocketAddress {
        val ip = InetAddress.getByName(host)
        return InetSocketAddress(ip, port)
    }

    companion object {
        fun manual(input: String): Computer? {
            val text = input.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() || it in "/?#@" }) return null
            val host: String
            val portText: String?
            when {
                text.startsWith("[") -> {
                    val end = text.indexOf(']')
                    if (end < 2) return null
                    host = text.substring(1, end)
                    val suffix = text.substring(end + 1)
                    portText = if (suffix.isEmpty()) null else suffix.takeIf { it.startsWith(":") }
                        ?.substring(1) ?: return null
                }
                text.count { it == ':' } == 1 -> {
                    host = text.substringBefore(':')
                    portText = text.substringAfter(':')
                }
                else -> {
                    host = text
                    portText = null
                }
            }
            if (host.isEmpty() || host.any { it == '[' || it == ']' }) return null
            val port = if (portText == null) DEFAULT_PORT else
                portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return Computer(text, host, port)
        }
    }
}

internal class Discovery(context: Context) : Closeable {
    private val manager = context.getSystemService(NsdManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val mutable = MutableStateFlow<List<Computer>>(emptyList())
    val computers = mutable.asStateFlow()
    private val available = linkedMapOf<String, Computer?>()
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var running = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(type: String) = Unit
        override fun onDiscoveryStopped(type: String) = Unit
        override fun onStartDiscoveryFailed(type: String, error: Int) = Unit
        override fun onStopDiscoveryFailed(type: String, error: Int) = Unit
        override fun onServiceFound(info: NsdServiceInfo) {
            handler.post {
                if (running && !available.containsKey(info.serviceName)) {
                    available[info.serviceName] = null
                    pending.addLast(info)
                    resolveNext()
                }
            }
        }
        override fun onServiceLost(info: NsdServiceInfo) {
            handler.post {
                available.remove(info.serviceName)
                pending.removeAll { it.serviceName == info.serviceName }
                publish()
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        try {
            manager.discoverServices("_hearport._udp", NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: RuntimeException) {
            running = false
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (!running || resolving || pending.isEmpty()) return
        val next = pending.removeFirst()
        resolving = true
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, error: Int) = finish(next, null)
                override fun onServiceResolved(info: NsdServiceInfo) = finish(next, info)
            })
        } catch (_: RuntimeException) {
            finish(next, null)
        }
    }

    @Suppress("DEPRECATION")
    private fun finish(request: NsdServiceInfo, resolved: NsdServiceInfo?) {
        handler.post {
            if (!running) return@post
            val name = request.serviceName
            if (available.containsKey(name)) {
                val identity = resolved?.attributes?.get("id")?.decodeToString()
                    ?.lowercase()?.takeIf { it.matches(Regex("[0-9a-f]{64}")) }
                val host = resolved?.host?.hostAddress
                if (host != null && resolved.port in 1..65535) {
                    available[name] = Computer(name, host, resolved.port, identity)
                } else {
                    available.remove(name)
                }
                publish()
            }
            resolving = false
            resolveNext()
        }
    }

    private fun publish() {
        mutable.value = available.values.filterNotNull()
            .distinctBy { it.identity ?: "${it.host}:${it.port}" }
            .sortedBy { it.name.lowercase() }
    }

    override fun close() {
        if (!running) return
        running = false
        runCatching { manager.stopServiceDiscovery(listener) }
        available.clear()
        pending.clear()
        mutable.value = emptyList()
    }
}
