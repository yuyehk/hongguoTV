// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.WeakHashMap
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient

/** Device-local, opt-in address selection. Never replace system DNS or alter TLS host names. */
enum class NetworkProtocol(val label: String) { AUTO("自动"), IPV4("仅 IPv4") }

object NetworkEgress : Dns {
    @Volatile var protocol = NetworkProtocol.AUTO
        private set
    private val pools = WeakHashMap<ConnectionPool, Unit>()

    override fun lookup(hostname: String): List<InetAddress> =
        selectAddresses(hostname, Dns.SYSTEM.lookup(hostname), protocol)

    internal fun selectAddresses(hostname: String, addresses: List<InetAddress>,
        mode: NetworkProtocol): List<InetAddress> =
        if (mode == NetworkProtocol.AUTO) addresses
        else addresses.filterIsInstance<Inet4Address>().ifEmpty { throw UnknownHostException(hostname) }

    internal fun register(pool: ConnectionPool) {
        synchronized(pools) { pools[pool] = Unit }
    }

    fun select(mode: NetworkProtocol) {
        val existing = synchronized(pools) {
            if (protocol == mode) return
            protocol = mode
            pools.keys.toList()
        }
        // Closing idle TLS sockets can block. Keep active streams, account requests and updates alive.
        if (existing.isNotEmpty()) Thread({
            existing.forEach { it.evictAll() }
        }, "hongguotv-network-pools").start()
    }
}

/** Clients copied with newBuilder share their current DNS and pool unless explicitly replaced. */
fun OkHttpClient.Builder.buildForApp(): OkHttpClient =
    dns(NetworkEgress).build().also { NetworkEgress.register(it.connectionPool) }
