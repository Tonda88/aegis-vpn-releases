package com.aegis.vpn.core

import com.aegis.vpn.data.ServerProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Выбирает сервер с наилучшим пингом.
 *
 * Задержка измеряется TCP-подключением к host:port: это тот же путь, который
 * использует туннель, и он не зависит от ICMP (его часто блокируют).
 * Все серверы проверяются параллельно, поэтому общее время ожидания —
 * не больше одного таймаута.
 */
object ServerSelector {

    const val DEFAULT_TIMEOUT_MS = 1500

    /** TCP-connect в миллисекундах или null, если сервер не ответил. */
    fun measure(host: String, port: Int, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Int? {
        if (host.isBlank() || port !in 1..65535) return null
        return runCatching {
            val started = System.nanoTime()
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            ((System.nanoTime() - started) / 1_000_000L).toInt().coerceAtLeast(1)
        }.getOrNull()
    }

    /**
     * Возвращает самый быстрый сервер или null, если ни один не ответил.
     * Один сервер не проверяется: выбирать не из чего, а задержка при
     * подключении пользователю не нужна.
     */
    suspend fun pickBest(
        servers: List<ServerProfile>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        probe: suspend (ServerProfile) -> Int? = { measure(it.host, it.port, timeoutMs) }
    ): ServerProfile? = rankByPing(servers, timeoutMs, probe).firstOrNull()

    /**
     * Все серверы, отсортированные по TCP-пингу (не ответившие — в конце).
     *
     * ВАЖНО: TCP-connect не гарантирует, что туннель реально работает: мёртвый
     * REALITY-эндпоинт принимает TCP и кажется самым быстрым. Поэтому результат
     * используется только как порядок перебора, а работоспособность проверяется
     * отдельно после подключения.
     */
    suspend fun rankByPing(
        servers: List<ServerProfile>,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        probe: suspend (ServerProfile) -> Int? = { measure(it.host, it.port, timeoutMs) }
    ): List<ServerProfile> {
        if (servers.isEmpty()) return emptyList()
        if (servers.size == 1) return servers

        val measured = coroutineScope {
            servers.map { server ->
                async(Dispatchers.IO) { server to probe(server) }
            }.awaitAll()
        }

        return measured
            .sortedWith(compareBy({ it.second == null }, { it.second ?: Int.MAX_VALUE }))
            .map { it.first }
    }
}
