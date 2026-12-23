package dev.pocketade

import kotlinx.coroutines.*
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.OpenFailException
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.FingerprintVerifier
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class Pairing(
    val name: String, val host: String, val port: Int, val username: String,
    val privateKey: String, val fingerprints: List<String>, val command: String,
) {
    companion object {
        fun parse(raw: String): Pairing {
            val j = JSONObject(raw)
            require(j.getInt("version") == 1) { "지원하지 않는 연결 파일 버전입니다." }
            val pins = j.getJSONArray("hostFingerprints").strings()
            require(pins.isNotEmpty() && pins.all { it.startsWith("SHA256:") }) { "PC 호스트 키가 필요합니다." }
            val port = j.getInt("port")
            require(port in 1..65535) { "SSH 포트가 올바르지 않습니다." }
            val key = j.getString("privateKey")
            require(key.contains("PRIVATE KEY")) { "SSH 개인 키가 없습니다." }
            return Pairing(j.getString("name"), j.getString("host"), port, j.getString("username"),
                key, pins, j.getString("command"))
        }
    }
}

/** The SSH channel is down. Callers may reconnect instead of reporting an error. */
class NotConnected(message: String) : IllegalStateException(message)

class SshRpc(private val onEvent: (JSONObject) -> Unit, private val onDisconnect: (String) -> Unit, private val onForwards: () -> Unit) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ssh: SSHClient? = null
    private var session: Session? = null
    private var channel: Session.Command? = null
    private var output: BufferedWriter? = null
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val writeLock = Any()
    private var generation = 0

    suspend fun connect(pair: Pairing) = withContext(Dispatchers.IO) {
        close()
        val currentGeneration = generation
        // Android's built-in BC omits X25519. SSHJ needs the bundled, complete provider.
        java.security.Security.removeProvider("BC")
        java.security.Security.addProvider(org.bouncycastle.jce.provider.BouncyCastleProvider())
        val client = SSHClient()
        try {
            client.connectTimeout = 12_000
            client.timeout = 0 // Agent turns and approvals may legitimately take minutes.
            client.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, port: Int, key: java.security.PublicKey): Boolean =
                    pair.fingerprints.any { FingerprintVerifier.getInstance(it).verify(hostname, port, key) }
                override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
            })
            ssh = client
            client.connect(pair.host, pair.port)
            val keys = client.loadKeys(pair.privateKey, null, null)
            client.authPublickey(pair.username, keys)
            client.connection.keepAlive.keepAliveInterval = 20
            session = client.startSession()
            channel = session!!.exec(pair.command)
            output = channel!!.outputStream.bufferedWriter(Charsets.UTF_8)
            val reader = channel!!.inputStream.bufferedReader(Charsets.UTF_8)
            val err = channel!!.errorStream
            scope.launch { runCatching { val bytes = ByteArray(8192); while (err.read(bytes) >= 0) { /* Drain only. */ } } }
            scope.launch {
                try {
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        if (line.length > 4 * 1024 * 1024) error("PC 응답이 너무 큽니다.")
                        val message = JSONObject(line)
                        if (message.has("id") && !message.isNull("id")) {
                            val waiting = pending.remove(message.getLong("id")) ?: continue
                            if (message.has("error")) waiting.completeExceptionally(IllegalStateException(
                                message.getJSONObject("error").optString("message", "PC 요청을 처리하지 못했습니다.")))
                            else waiting.complete(message.optJSONObject("result") ?: JSONObject())
                        } else if (message.optString("method") == "event") {
                            onEvent(message.getJSONObject("params"))
                        }
                    }
                    if (currentGeneration == generation) lost("PC 연결이 끊겼습니다. 다시 연결하면 작업을 이어갈 수 있어요.")
                } catch (e: Exception) {
                    if (currentGeneration == generation) lost(e.message ?: "SSH 연결이 끊겼습니다.")
                }
            }
        } catch (e: Exception) {
            close()
            throw IllegalStateException("PC에 연결하지 못했습니다. Tailscale과 SSH를 확인해 주세요. ${e.message ?: ""}", e)
        }
    }

    suspend fun call(method: String, params: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        val id = ids.incrementAndGet()
        val answer = CompletableDeferred<JSONObject>()
        pending[id] = answer
        try {
            val raw = JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", method).put("params", params).toString()
            synchronized(writeLock) {
                val writer = output ?: throw NotConnected("먼저 PC에 연결해 주세요.")
                writer.write(raw)
                writer.newLine()
                writer.flush()
            }
            // Not withTimeout: its exception is a CancellationException, which callers rethrow and would end silently.
            withTimeoutOrNull(90_000) { answer.await() } ?: error("PC가 90초 동안 응답하지 않았어요. 다시 시도해 주세요.")
        } finally { pending.remove(id) }
    }

    /** A phone loopback port tunnelled to `localhost:[remote]` on the PC. It outlives reconnects; each connection uses the current SSH link. */
    private class Forward(val server: ServerSocket, val remote: Int) {
        val open = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var used = System.currentTimeMillis()
    }
    private val forwards = ConcurrentHashMap<Int, Forward>()
    private var idleWatch: Job? = null
    /** PC ports with an open tunnel. */
    val forwardedPorts: List<Int> get() = forwards.keys.sorted()

    /**
     * Returns the phone port that reaches `localhost:[remote]` on the PC. The same number when it is free (so absolute
     * links and dev-server sockets keep working), otherwise any. Only the phone itself can connect: it binds loopback.
     */
    @Synchronized fun forward(remote: Int): Int {
        val client = ssh ?: throw NotConnected("먼저 PC에 연결해 주세요.")
        forwards[remote]?.let { it.used = System.currentTimeMillis(); return it.server.localPort }
        // Try once first, so a refused tunnel or an idle port becomes a message instead of a blank browser page.
        try { client.newDirectConnection("localhost", remote).close() }
        catch (e: OpenFailException) {
            throw IllegalStateException(if (e.reason == OpenFailException.Reason.CONNECT_FAILED)
                "PC의 localhost:$remote 에서 실행 중인 서버가 없어요."
            else "PC가 터널을 허용하지 않아요. PC에서 `python3 server/pocket_ade.py tunnels`를 한 번 실행해 주세요.", e)
        }
        val loopback = InetAddress.getLoopbackAddress()
        val server = runCatching { ServerSocket(remote, 50, loopback) }.getOrNull() ?: ServerSocket(0, 50, loopback)
        val forward = Forward(server, remote)
        forwards[remote] = forward
        scope.launch {
            while (isActive && !server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                forward.used = System.currentTimeMillis()
                launch { relay(socket, forward) }
            }
        }
        if (idleWatch?.isActive != true) idleWatch = scope.launch {
            // A tunnel nobody used for ten minutes closes, so a forgotten preview does not hold the connection awake.
            while (isActive && forwards.isNotEmpty()) {
                delay(60_000)
                val idle = forwards.values.filter { it.open.get() == 0 && System.currentTimeMillis() - it.used > 10 * 60_000L }
                idle.forEach { forwards.remove(it.remote); runCatching { it.server.close() } }
                if (idle.isNotEmpty()) onForwards()
            }
        }
        onForwards()
        return server.localPort
    }

    private suspend fun relay(socket: Socket, forward: Forward) = coroutineScope {
        forward.open.incrementAndGet()
        try {
            // "localhost" lets sshd try both ::1 and 127.0.0.1, whichever the dev server listens on.
            val channel = (ssh ?: return@coroutineScope).newDirectConnection("localhost", forward.remote)
            try {
                val up = launch(Dispatchers.IO) { pump(socket.getInputStream(), channel.outputStream) }
                pump(channel.inputStream, socket.getOutputStream())
                // Closing both ends unblocks the upload pump's read, so this scope can finish.
                runCatching { socket.close() }; runCatching { channel.close() }
                up.join()
            } finally { runCatching { channel.close() } }
        } catch (e: Exception) { /* The browser sees a closed connection. */ }
        finally {
            runCatching { socket.close() }
            forward.open.decrementAndGet(); forward.used = System.currentTimeMillis()
        }
    }

    private fun pump(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(32 * 1024)
        runCatching { while (true) { val n = from.read(buffer); if (n < 0) break; to.write(buffer, 0, n); to.flush() } }
        runCatching { to.close() }
    }

    fun closeForwards() {
        forwards.values.forEach { runCatching { it.server.close() } }
        forwards.clear()
        onForwards()
    }

    private fun lost(message: String) {
        close()
        onDisconnect(message)
    }

    fun close() {
        generation++
        output = null
        pending.values.forEach { it.completeExceptionally(NotConnected("SSH 연결이 종료됐습니다.")) }
        pending.clear()
        runCatching { channel?.close() }
        runCatching { session?.close() }
        runCatching { ssh?.disconnect() }
        runCatching { ssh?.close() }
        channel = null
        session = null
        ssh = null
    }
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
fun obj(vararg values: Pair<String, Any?>) = JSONObject().apply { values.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }
