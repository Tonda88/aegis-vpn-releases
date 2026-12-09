package com.aegis.vpn.desktop

import com.aegis.vpn.config.ConfigParser
import com.aegis.vpn.config.SingBoxConfig
import com.aegis.vpn.data.ServerProfile
import com.aegis.vpn.data.VpnSnapshot
import com.aegis.vpn.data.VpnStatus
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

class VpnEngine {
    private val _state = MutableStateFlow(VpnSnapshot())
    val state: StateFlow<VpnSnapshot> = _state
    private var process: Process? = null
    private var logJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val workDir = File(System.getenv("APPDATA") ?: System.getProperty("user.home"), "AegisVPN-Desktop").apply { mkdirs() }
    private val configFile = File(workDir, "config.json")
    private val logFile = File(workDir, "sing-box.log")
    @Volatile var proxyDomains: Set<String> = emptySet()

    fun connect(profile: ServerProfile, candidates: List<ServerProfile> = emptyList()) {
        _state.value = VpnSnapshot(VpnStatus.CONNECTING, profile.name)
        scope.launch {
            // Stop the previous sing-box before the new one starts: otherwise it may
            // still hold the local proxy port and the health check would probe the
            // old tunnel instead of the new one.
            stopExistingProcess()
            try {
                // zapret/winws uses WinDivert and conflicts with the sing-box TUN adapter.
                ConflictManager.stopDpiBypass()

                val queue = LinkedHashMap<String, ServerProfile>()
                queue[profile.id] = profile
                candidates.forEach { candidate ->
                    if (candidate.id != profile.id && !HealthRegistry.isBad(candidate.id)) {
                        queue[candidate.id] = candidate
                    }
                }
                // Last resort: endpoints that failed recently may have recovered.
                candidates.forEach { candidate ->
                    if (candidate.id != profile.id && HealthRegistry.isBad(candidate.id)) {
                        queue[candidate.id] = candidate
                    }
                }

                var lastError: String? = null
                var attempt = 0
                for (candidate in queue.values) {
                    if (++attempt > MAX_ATTEMPTS) break
                    if (attempt > 1) {
                        _state.value = VpnSnapshot(
                            VpnStatus.CONNECTING, candidate.name,
                            "Предыдущий сервер не пропускает трафик — пробуем «${candidate.name}»"
                        )
                    }
                    val started = startAndVerify(candidate)
                    if (started != null) {
                        HealthRegistry.markGood(candidate.id)
                        _state.value = VpnSnapshot(VpnStatus.CONNECTED, candidate.name, started.note, started.startedAt)
                        monitorExit(started.process)
                        return@launch
                    }
                    HealthRegistry.markBad(candidate.id)
                    lastError = "Сервер «${candidate.name}» не пропускает трафик"
                }

                _state.value = VpnSnapshot(
                    VpnStatus.ERROR, profile.name,
                    lastError ?: "Не удалось подключиться"
                )
            } catch (e: Exception) {
                _state.value = VpnSnapshot(VpnStatus.ERROR, profile.name, e.message?.take(300) ?: "Ошибка подключения")
            }
        }
    }

    /** Starts sing-box for one profile and verifies that real traffic goes through it. */
    private suspend fun startAndVerify(profile: ServerProfile): Started? {
        val parsed = ConfigParser.parse(profile.raw).getOrThrow()
        val exe = findSingBox() ?: error("sing-box.exe не найден. Поместите sing-box.exe рядом с приложением или в папку tools.")

        fun logTail(n: Int = 8): String = runCatching { logFile.readLines().takeLast(n).joinToString(" | ") }.getOrDefault("")
        // sing-box colours its log; strip ANSI escapes before showing it in the UI.
        fun plain(text: String): String = text.replace(Regex("\\u001B\\[[0-9;]*m"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
        fun isBindError(t: String) = t.contains("address already in use", true) || t.contains("bind:", true) || t.contains("Only one usage", true)
        fun isTunFail(t: String) = t.contains("Access is denied", true) || t.contains("configure tun", true) || t.contains("wintun", true) || t.contains("operation not permitted", true)

        suspend fun startWith(tun: Boolean, port: Int): Started? {
            configFile.writeText(SingBoxConfig.build(parsed, tun, port, proxyDomains))
            runCatching { logFile.writeText("") }
            val pb = ProcessBuilder(exe.absolutePath, "run", "-c", configFile.absolutePath)
                .directory(exe.parentFile ?: workDir)
                .redirectErrorStream(true)
            pb.environment()["ENABLE_DEPRECATED_SPECIAL_OUTBOUNDS"] = "true"
            val p = pb.start()
            process = p
            val startedAt = System.currentTimeMillis()
            logJob = scope.launch {
                runCatching {
                    logFile.bufferedWriter().use { w ->
                        p.inputStream.bufferedReader().forEachLine { line ->
                            w.appendLine(line); w.flush()
                        }
                    }
                }
            }
            delay(1500)
            if (!p.isAlive) {
                runCatching { p.waitFor(1, TimeUnit.SECONDS) }
                runCatching { if (p.isAlive) p.destroyForcibly() }
                logJob?.cancel()
                logJob = null
                process = null
                delay(200)
                return null
            }
            // A live sing-box process proves nothing: dead REALITY endpoints accept
            // TCP but never answer the handshake, so traffic silently stalls.
            if (!awaitTunnel(port)) {
                runCatching { p.destroyForcibly() }
                logJob?.cancel()
                logJob = null
                if (process === p) process = null
                delay(150)
                return null
            }
            return Started(p, startedAt, null, port)
        }

        var usedPort = 2080
        var running = startWith(tun = true, port = usedPort)
        var proxyFallback = false
        var portNote: String? = null
        if (running == null) {
            var tail = logTail()
            if (isTunFail(tail)) {
                // try proxy-only, possibly on different ports if bind conflict
                for (port in listOf(2080, 2081, 2082, 2083, 8888)) {
                    usedPort = port
                    running = startWith(tun = false, port = port)
                    if (running != null) { proxyFallback = true; break }
                    tail = logTail()
                    if (!isBindError(tail)) break
                }
                if (usedPort != 2080 && running != null) portNote = "прокси 127.0.0.1:$usedPort"
            } else if (isBindError(tail)) {
                // try other ports keeping TUN attempt as failed path? try proxy-only with alt ports
                for (port in listOf(2081, 2082, 2083, 8888)) {
                    usedPort = port
                    running = startWith(tun = true, port = port)
                    if (running != null) break
                    tail = logTail()
                    if (isTunFail(tail)) {
                        for (p2 in listOf(port, 2080, 2081, 2082, 2083, 8888).distinct()) {
                            usedPort = p2
                            running = startWith(tun = false, port = p2)
                            if (running != null) { proxyFallback = true; break }
                            if (!isBindError(logTail())) break
                        }
                        break
                    }
                    if (!isBindError(tail)) break
                }
                if (usedPort != 2080 && running != null) portNote = "прокси 127.0.0.1:$usedPort"
            }
            if (running == null) return null
        }

        val note = when {
            proxyFallback && portNote != null -> "TUN недоступен — включён $portNote (запустите от имени администратора для режима всего трафика)"
            proxyFallback -> "TUN недоступен — включён прокси 127.0.0.1:$usedPort (запустите от имени администратора для режима всего трафика)"
            portNote != null -> "Подключено ($portNote)"
            else -> null
        }
        return running.copy(note = note)
    }

    /**
     * Sends a real HTTP request through the local mixed inbound. Any 2xx/3xx answer
     * means the VLESS/REALITY tunnel actually carries data; a timeout or 5xx means
     * the endpoint is dead even though its TCP port is open.
     */
    private fun awaitTunnel(proxyPort: Int, budgetMs: Long = 9000L): Boolean {
        val deadline = System.currentTimeMillis() + budgetMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", proxyPort), 500)
                    socket.soTimeout = 3500
                    val request = "GET http://cp.cloudflare.com/generate_204 HTTP/1.1\r\n" +
                        "Host: cp.cloudflare.com\r\nUser-Agent: AegisVPN\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().apply {
                        write(request.toByteArray())
                        flush()
                    }
                    val status = socket.getInputStream().bufferedReader().readLine().orEmpty()
                    if (status.startsWith("HTTP/1.1 2") || status.startsWith("HTTP/1.1 3")) return true
                }
            } catch (_: Throwable) {
                // not listening yet or upstream dead — retry until the budget expires
            }
            Thread.sleep(300)
        }
        return false
    }

    private fun monitorExit(p: Process) {
        scope.launch {
            val code = p.waitFor()
            if (process === p) {
                process = null
                val current = _state.value
                if (current.status == VpnStatus.CONNECTED || current.status == VpnStatus.CONNECTING) {
                    val tail = runCatching { logFile.readLines().takeLast(6).joinToString(" | ") }.getOrDefault("")
                    _state.value = VpnSnapshot(VpnStatus.ERROR, current.serverName, "Соединение завершено ($code): ${tail.take(200)}")
                }
            }
        }
    }

    fun disconnect() {
        val name = _state.value.serverName
        _state.value = VpnSnapshot(VpnStatus.STOPPING, name)
        scope.launch {
            stopExistingProcess()
            _state.value = VpnSnapshot(VpnStatus.DISCONNECTED)
        }
    }

    private fun stopExistingProcess() {
        val p = process
        process = null
        if (p != null) {
            runCatching {
                p.destroy()
                p.waitFor(2, TimeUnit.SECONDS)
                if (p.isAlive) p.destroyForcibly()
            }
        }
        logJob?.cancel()
        logJob = null
    }

    val isActive: Boolean get() = _state.value.status == VpnStatus.CONNECTED || _state.value.status == VpnStatus.CONNECTING
    val isTransitioning: Boolean get() = _state.value.status == VpnStatus.CONNECTING || _state.value.status == VpnStatus.STOPPING


    private fun findSingBox(): File? {
        val names = listOf("sing-box.exe", "sing-box")
        val candidates = mutableListOf<File>()
        // next to running app/jar
        val codeSrc = runCatching { File(VpnEngine::class.java.protectionDomain.codeSource.location.toURI()).parentFile }.getOrNull()
        if (codeSrc != null) names.forEach { candidates.add(File(codeSrc, it)) }
        val cwd = File(System.getProperty("user.dir"))
        names.forEach { candidates.add(File(cwd, it)) }
        names.forEach { candidates.add(File(cwd, "tools/$it")) }
        names.forEach { candidates.add(File(cwd, "tools/sing-box-1.14.4-windows-amd64/$it")) }
        // known dev location
        names.forEach { candidates.add(File("C:\\vpnapp\\tools", it)) }
        names.forEach { candidates.add(File("C:\\vpnapp\\tools\\sing-box-1.14.4-windows-amd64", it)) }
        return candidates.firstOrNull { it.exists() && it.isFile }
    }

    private data class Started(
        val process: Process,
        val startedAt: Long,
        val note: String?,
        val proxyPort: Int
    )

    private companion object {
        const val MAX_ATTEMPTS = 4
    }
}

/**
 * Remembers endpoints that failed the end-to-end check so the next connect does
 * not pick them again (a TCP-open but dead endpoint can look like the fastest one).
 */
object HealthRegistry {
    private const val BAD_FOR_MS = 10 * 60 * 1000L
    private val badUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun isBad(id: String): Boolean = (badUntil[id] ?: 0L) > System.currentTimeMillis()

    fun markBad(id: String) {
        badUntil[id] = System.currentTimeMillis() + BAD_FOR_MS
    }

    fun markGood(id: String) {
        badUntil.remove(id)
    }
}
