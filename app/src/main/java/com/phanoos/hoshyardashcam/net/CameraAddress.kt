package com.phanoos.hoshyardashcam.net

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Understands what people type as a camera address: a single address ("192.168.0.1",
 * "192.168.0.1:8080", "http://192.168.0.1/") or a whole range ("192.168.0.0/24", "192.168.0.x",
 * "192.168.0.1-50"). Persian and Arabic digits are accepted too.
 */
object CameraAddress {
    fun normalize(input: String): String = buildString {
        for (c in input) when (c) {
            in '۰'..'۹' -> append('0' + (c - '۰'))
            in '٠'..'٩' -> append('0' + (c - '٠'))
            '٫', '،', ',' -> append('.')
            else -> if (!c.isWhitespace() && c.category != CharCategory.FORMAT) append(c)
        }
    }.substringAfter("://")

    private val CIDR = Regex("""^(\d+\.\d+\.\d+)\.(\d+)/(\d+)$""")
    private val WILDCARD = Regex("""^(\d+\.\d+\.\d+)\.(?:[xX*]|0)$""")
    private val FROM_TO = Regex("""^(\d+\.\d+\.\d+)\.(\d+)-(?:\d+\.\d+\.\d+\.)?(\d+)$""")

    /** Every address meant by [input]: one entry for a single address, several for a range, none if blank. */
    fun expand(input: String?): List<String> {
        val s = normalize(input.orEmpty())
        if (s.isEmpty()) return emptyList()
        CIDR.find(s)?.destructured?.let { (net, host, bits) ->
            // Dashcam networks are small: anything wider than /24 is searched around the typed address only.
            val prefix = bits.toInt().coerceIn(24, 32)
            if (prefix == 32) return listOf("$net.$host")
            val size = 1 shl (32 - prefix)
            val first = host.toInt().coerceIn(0, 255) / size * size
            return hosts(net, first + 1, first + size - 2)
        }
        WILDCARD.find(s)?.let { return hosts(it.groupValues[1], 1, 254) }
        FROM_TO.find(s)?.destructured?.let { (net, a, b) -> return hosts(net, a.toInt(), b.toInt()) }
        return listOf(s.substringBefore('/'))
    }

    fun isRange(input: String?) = expand(input).size > 1

    /** All addresses in the same /24 as [ip]. */
    fun subnetOf(ip: String?): List<String> {
        val net = ip?.let { Regex("""^(\d+\.\d+\.\d+)\.\d+$""").find(hostOnly(it)) }?.groupValues?.get(1) ?: return emptyList()
        return hosts(net, 1, 254)
    }

    private fun hosts(net: String, from: Int, to: Int): List<String> {
        val range = from.coerceIn(1, 254)..to.coerceIn(1, 254)
        // .1 and .254 are where nearly all cameras live: look there first.
        return (listOf(1, 254).filter { it in range } + range.filter { it != 1 && it != 254 }).map { "$net.$it" }
    }
}

/** Finds which addresses answer at all, much faster than waiting for HTTP timeouts one by one. */
object PortScan {
    private const val PARALLEL = 200
    private val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PARALLEL)

    private fun isOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            true
        } catch (_: Exception) {
            false
        }

    /** True if a video (RTSP) server answers there, whatever its answer is. Blocking. */
    fun speaksRtsp(host: String, port: Int, timeoutMs: Int): Boolean =
        try {
            Socket().use {
                it.connect(InetSocketAddress(host, port), timeoutMs)
                it.soTimeout = timeoutMs
                it.getOutputStream().write("OPTIONS rtsp://$host:$port/ RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                val head = ByteArray(5)
                it.getInputStream().let { s -> head.indices.forEach { i -> head[i] = s.read().toByte() } }
                String(head, Charsets.US_ASCII) == "RTSP/"
            }
        } catch (_: Exception) {
            false
        }

    /** The hosts that accept a connection on any of [ports], with the ports that are open, in the order given. */
    suspend fun scan(hosts: Collection<String>, ports: List<Int>, timeoutMs: Int): Map<String, List<Int>> = coroutineScope {
        val jobs = hosts.flatMap { h -> ports.map { p -> async(io) { Triple(h, p, isOpen(h, p, timeoutMs)) } } }
        val open = jobs.awaitAll().filter { it.third }
        val found = open.groupBy({ it.first }, { it.second })
        hosts.filter { it in found }.associateWith { found.getValue(it) }
    }
}
