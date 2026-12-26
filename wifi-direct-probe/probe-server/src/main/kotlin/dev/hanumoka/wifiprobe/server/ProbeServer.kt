package dev.hanumoka.wifiprobe.server

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * PC가 보내는 시험 데이터를 받아 세는 서버다. 받은 내용은 저장하지 않는다.
 *
 * UDP: 왕복 시간 확인(PING)과 화면 한 장을 흉내 낸 묶음(FRAME)을 받는다.
 * TCP: 연결마다 명령 한 줄을 받는다. HELLO, SINK, REPORT <번호>, REPLIES.
 *
 * REPLIES 연결이 열려 있는 동안 UDP 답장을 그 연결로 보낸다. 폰에 VPN이 켜져 있으면 UDP 답장이 다른 연결로
 * 나갈 수 있지만, PC가 먼저 연 TCP 연결의 답은 들어온 길로 돌아간다.
 *
 * Android API를 쓰지 않으므로 PC에서도 그대로 실행해 시험할 수 있다.
 */
class ProbeServer(
    private val port: Int = DEFAULT_PORT,
    private val deviceInfo: () -> Map<String, Any?>,
    private val onEvent: (String) -> Unit,
) : Closeable {
    private val udp = DatagramSocket(null)
    private val tcp = ServerSocket()
    private val slots = Semaphore(4)
    private val replies = AtomicReference<OutputStream?>()
    private val runs = object : LinkedHashMap<Int, RunStats>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, RunStats>) = size > 16
    }

    // 안드로이드에서는 receive()가 기다리는 동안 udp의 설정을 읽으면 함께 멈춘다. 시작할 때 한 번만 읽는다.
    @Volatile private var udpReceiveBuffer = 0
    @Volatile private var running = false

    fun start() {
        try {
            udp.reuseAddress = true
            udp.receiveBufferSize = 4 * 1024 * 1024
            udpReceiveBuffer = udp.receiveBufferSize
            udp.bind(InetSocketAddress(port))
            tcp.reuseAddress = true
            tcp.bind(InetSocketAddress(port))
        } catch (e: IOException) {
            close()
            throw e
        }
        running = true
        thread(name = "probe-udp", isDaemon = true, priority = Thread.MAX_PRIORITY) { udpLoop() }
        thread(name = "probe-tcp", isDaemon = true) { tcpLoop() }
    }

    override fun close() {
        running = false
        udp.close()
        tcp.close()
    }

    private fun udpLoop() {
        val buffer = ByteArray(2048)
        val view = ByteBuffer.wrap(buffer)
        val packet = DatagramPacket(buffer, buffer.size)
        var lastError: String? = null
        while (running) {
            try {
                packet.length = buffer.size
                udp.receive(packet)
                val now = System.nanoTime()
                if (packet.length < PING_SIZE || view.getInt(0) != MAGIC) continue
                when (buffer[4]) {
                    PING -> {
                        buffer[4] = PONG
                        reply(packet)
                    }
                    FRAME -> if (packet.length >= FRAME_HEADER && countFramePacket(view, now)) {
                        buffer[4] = FRAME_ACK
                        packet.length = ACK_SIZE
                        reply(packet)
                    }
                }
            } catch (e: IOException) {
                if (udp.isClosed) return
                // 접속이 끊기는 순간에는 답장을 보내지 못할 수 있다. 서버는 계속 받고, 같은 이유는 한 번만 알린다.
                if (e.message != lastError) {
                    lastError = e.message
                    onEvent("답장을 보내지 못했습니다: ${e.message}")
                }
                Thread.sleep(5)
            }
        }
    }

    /** TCP에서는 메시지의 끝을 알 수 있게 길이 한 바이트를 앞에 붙인다. */
    private fun reply(packet: DatagramPacket) {
        val out = replies.get() ?: return udp.send(packet)
        val message = ByteArray(packet.length + 1)
        message[0] = packet.length.toByte()
        System.arraycopy(packet.data, 0, message, 1, packet.length)
        out.write(message)
    }

    private fun holdReplies(socket: Socket, input: InputStream) {
        val out = socket.getOutputStream()
        socket.soTimeout = 0
        out.write("{\"ok\":true}\n".toByteArray())
        replies.set(out)
        try {
            while (input.read() >= 0) Unit
        } finally {
            replies.compareAndSet(out, null)
        }
    }

    /** 이 패킷으로 화면 한 장이 모두 모였으면 true를 돌려준다. */
    private fun countFramePacket(view: ByteBuffer, now: Long): Boolean {
        val run = view.getShort(5).toInt() and 0xFFFF
        val frame = view.getInt(7)
        val index = view.getShort(11).toInt() and 0xFFFF
        val count = view.getShort(13).toInt() and 0xFFFF
        if (count == 0 || count > MAX_PACKETS_PER_FRAME || index >= count) return false
        return synchronized(runs) { runs.getOrPut(run) { RunStats() }.add(frame, index, count, now) }
    }

    private fun tcpLoop() {
        while (running) {
            val socket = try {
                tcp.accept()
            } catch (e: IOException) {
                if (tcp.isClosed) return
                Thread.sleep(50)
                continue
            }
            if (!slots.tryAcquire()) {
                socket.close()
                continue
            }
            thread(name = "probe-command", isDaemon = true) {
                try {
                    socket.use(::handleCommand)
                } catch (e: IOException) {
                    onEvent("명령 처리 중 연결이 끊겼습니다: ${e.message}")
                } finally {
                    slots.release()
                }
            }
        }
    }

    private fun handleCommand(socket: Socket) {
        socket.soTimeout = 15_000
        socket.tcpNoDelay = true
        val input = socket.getInputStream()
        val command = readLine(input) ?: return
        if (command == "REPLIES") return holdReplies(socket, input)
        val reply: Map<String, Any?> = when {
            command == "HELLO" -> {
                onEvent("PC가 접속했습니다: ${socket.inetAddress.hostAddress}")
                mapOf("app" to "wifi-direct-probe", "protocol" to 1, "udpReceiveBuffer" to udpReceiveBuffer) + deviceInfo()
            }
            command == "SINK" -> sink(input).also { onEvent("연속 전송: ${it["bytes"]}바이트를 받았습니다") }
            command.startsWith("REPORT ") && command.drop(7).toIntOrNull() != null -> {
                val run = command.drop(7).toInt()
                val report = synchronized(runs) { runs[run]?.report() } ?: mapOf("packets" to 0, "framesCompleted" to 0)
                onEvent("화면 전송 시험 $run: ${report["framesCompleted"]}장을 온전히 받았습니다")
                report
            }
            else -> mapOf("error" to "unknown command")
        }
        socket.getOutputStream().write((toJson(reply) + "\n").toByteArray())
        socket.getOutputStream().flush()
    }

    private fun sink(input: InputStream): Map<String, Any?> {
        val buffer = ByteArray(256 * 1024)
        var total = 0L
        var first = 0L
        var last = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            last = System.nanoTime()
            if (total == 0L) first = last
            total += n
        }
        return mapOf("bytes" to total, "milliseconds" to (last - first) / 1e6)
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (line.length < 64) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return line.toString().trim()
            line.append(c.toChar())
        }
        return null
    }

    private class RunStats {
        private class Pending(count: Int) {
            val seen = BitSet(count)
        }

        private val pending = object : LinkedHashMap<Int, Pending>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Pending>) = size > 256
        }
        private val gapsMicros = ArrayList<Long>()
        private var packets = 0L
        private var completed = 0
        private var lastCompletion = 0L

        fun add(frame: Int, index: Int, count: Int, now: Long): Boolean {
            val state = pending.getOrPut(frame) { Pending(count) }
            if (state.seen[index]) return false
            state.seen.set(index)
            packets++
            if (state.seen.cardinality() < count) return false
            pending.remove(frame)
            completed++
            if (lastCompletion != 0L && gapsMicros.size < 100_000) gapsMicros += (now - lastCompletion) / 1000
            lastCompletion = now
            return true
        }

        fun report(): Map<String, Any?> {
            val sorted = gapsMicros.sorted()
            fun at(q: Double) = if (sorted.isEmpty()) null else sorted[((sorted.size - 1) * q).toInt()] / 1000.0
            return mapOf(
                "packets" to packets,
                "framesCompleted" to completed,
                "gapMsP50" to at(0.5),
                "gapMsP99" to at(0.99),
                "gapMsMax" to at(1.0),
            )
        }
    }

    companion object {
        const val DEFAULT_PORT = 28650
        private const val MAGIC = 0x5A4D5031 // "ZMP1"
        private const val PING: Byte = 1
        private const val PONG: Byte = 2
        private const val FRAME: Byte = 3
        private const val FRAME_ACK: Byte = 4
        private const val PING_SIZE = 9
        private const val ACK_SIZE = 11
        private const val FRAME_HEADER = 15
        private const val MAX_PACKETS_PER_FRAME = 4096
    }
}

private fun toJson(value: Any?): String = when (value) {
    null -> "null"
    is Number, is Boolean -> value.toString()
    is Map<*, *> -> value.entries.joinToString(",", "{", "}") { "${toJson(it.key.toString())}:${toJson(it.value)}" }
    is Iterable<*> -> value.joinToString(",", "[", "]") { toJson(it) }
    else -> value.toString().asSequence().joinToString("", "\"", "\"") {
        when {
            it == '"' || it == '\\' -> "\\$it"
            it < ' ' || it > '~' -> "\\u%04x".format(it.code)
            else -> it.toString()
        }
    }
}
