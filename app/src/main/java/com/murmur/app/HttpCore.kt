package com.murmur.app

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Single-flight, short-TTL DNS cache to eliminate repeated `netd` IPC lookups and duplicate
 * concurrent resolutions across cloud warm-ups, progressive chunks, and WebSocket connects.
 */
internal object CachedDns : Dns {
    private const val TTL_NS = 60_000_000_000L
    private data class Entry(val addresses: List<InetAddress>, val expiresNs: Long)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<List<InetAddress>>>()

    override fun lookup(hostname: String): List<InetAddress> =
        lookup(hostname, Dns.SYSTEM::lookup, System::nanoTime)

    internal fun lookup(
        hostname: String,
        resolver: (String) -> List<InetAddress>,
        nowNs: () -> Long = System::nanoTime,
    ): List<InetAddress> {
        val now = nowNs()
        cache[hostname]?.let { if (now < it.expiresNs) return it.addresses }

        val mine = CompletableFuture<List<InetAddress>>()
        val existing = inFlight.putIfAbsent(hostname, mine)
        if (existing != null) {
            return try {
                existing.get()
            } catch (e: ExecutionException) {
                throw (e.cause ?: e)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw UnknownHostException("DNS lookup interrupted for $hostname")
            }
        }

        return try {
            val resolved = resolver(hostname)
            cache[hostname] = Entry(resolved, nowNs() + TTL_NS)
            mine.complete(resolved)
            resolved
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(hostname, mine)
        }
    }

    fun invalidate(hostname: String) {
        cache.remove(hostname)
    }

    internal fun clearForTest() {
        cache.clear()
        inFlight.clear()
    }
}

/**
 * Shared OkHttp core: one [CachedDns], one mobile-NAT-aligned [ConnectionPool] (6 sockets, 90 s),
 * and one TLS/Conscrypt context derived by [Gemini] and [GroqClient].
 */
internal object HttpCore {
    val connectionPool: ConnectionPool by lazy {
        ConnectionPool(6, 90, TimeUnit.SECONDS)
    }

    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(CachedDns)
            .connectionPool(connectionPool)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }
}
