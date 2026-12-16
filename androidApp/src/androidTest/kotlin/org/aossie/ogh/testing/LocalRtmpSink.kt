package org.aossie.ogh.testing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Lightweight local RTMP sink (`127.0.0.1:0`) for instrumented tests.
 *
 * Covers just enough of RTMP 1.0, AMF0, and FLV for RootEncoder 2.7.5 to connect,
 * publish, and stream H.264 video (simple handshake, chunk types 0–3, `connect` /
 * `createStream` / `publish`, and `onMetaData`). Audio packets are ignored.
 *
 * Specs for cross-checking wire formats:
 * - RTMP 1.0 (sec. 5.2 handshake, sec. 5.3 chunking, sec. 7.2 commands):
 *   https://github.com/veovera/enhanced-rtmp/blob/main/docs/legacy/rtmp-v1-0-spec.pdf
 * - AMF0 (sec. 2 markers):
 *   https://github.com/veovera/enhanced-rtmp/blob/main/docs/legacy/amf0-file-format-spec.pdf
 * - FLV v10 (Annex E.4.3.1 video tags, E.5 metadata):
 *   https://github.com/veovera/enhanced-rtmp/blob/main/docs/legacy/video-file-format-v10-0-spec.pdf
 * - RootEncoder client: https://github.com/pedroSG94/RootEncoder
 */
class LocalRtmpSink(
    val streamKey: String = "test-key",
) : Closeable {

    data class VideoFrame(
        val index: Int,
        val timestamp: Long,
        val keyFrame: Boolean,
        val payload: ByteArray,
    )

    data class SinkSnapshot(
        val connectionCount: Int,
        val activeConnectionCount: Int,
        val publishCount: Int,
        val videoFrameCount: Int,
        val sequenceHeaderChangeCount: Int,
        val sequenceHeader: AvcConfigInfo?,
        val sequenceHeaderPayload: ByteArray?,
        val metadata: Map<String, Any?>?,
        val videoFrames: List<VideoFrame>,
        val publishedStreamNames: List<String>,
        val lastError: String?,
    )

    private val serverSocket = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    }
    val port: Int = serverSocket.localPort
    val url: String = "rtmp://127.0.0.1:$port/live"

    private val running = AtomicBoolean(true)
    private val lock = Any()
    private val activeSockets = mutableSetOf<Socket>()

    private var connectionCount = 0
    private var publishCount = 0
    private var videoFrameCount = 0
    private var sequenceHeaderChangeCount = 0
    private var sequenceHeaderPayload: ByteArray? = null
    private var sequenceHeader: AvcConfigInfo? = null
    private var metadata: Map<String, Any?>? = null
    private val videoFrames = ArrayDeque<VideoFrame>()
    private val publishedStreamNames = mutableListOf<String>()
    private var lastError: String? = null

    private val acceptThread = Thread({ acceptLoop() }, "LocalRtmpSink-$port").apply {
        isDaemon = true
        start()
    }

    fun awaitConnectionCount(count: Int = 1, timeoutMs: Long = 30_000): Boolean =
        awaitCondition(timeoutMs) { connectionCount >= count }

    fun awaitPublish(timeoutMs: Long = 60_000, count: Int = 1): Boolean =
        awaitCondition(timeoutMs) { publishCount >= count }

    /** Waits until [count] frames arrive, optionally requiring a keyframe from [fromIndex]. */
    fun awaitVideoFrames(
        count: Int,
        timeoutMs: Long = 45_000,
        requireKeyframe: Boolean = false,
        fromIndex: Int = 0,
    ): Boolean = awaitCondition(timeoutMs) {
        videoFrameCount >= count &&
            (!requireKeyframe || videoFrames.any { it.index >= fromIndex && it.keyFrame })
    }

    fun awaitDisconnected(timeoutMs: Long = 15_000): Boolean =
        awaitCondition(timeoutMs) { activeSockets.isEmpty() }

    private fun awaitCondition(timeoutMs: Long, check: () -> Boolean): Boolean =
        awaitUntil(timeoutMs) { synchronized(lock, check) }

    fun snapshot(): SinkSnapshot = synchronized(lock) {
        SinkSnapshot(
            connectionCount = connectionCount,
            activeConnectionCount = activeSockets.size,
            publishCount = publishCount,
            videoFrameCount = videoFrameCount,
            sequenceHeaderChangeCount = sequenceHeaderChangeCount,
            sequenceHeader = sequenceHeader?.copyBytes(),
            sequenceHeaderPayload = sequenceHeaderPayload?.copyOf(),
            metadata = metadata?.toMap(),
            videoFrames = videoFrames.map { it.copy(payload = it.payload.copyOf()) },
            publishedStreamNames = publishedStreamNames.toList(),
            lastError = lastError,
        )
    }

    override fun close() {
        val toClose = synchronized(lock) {
            if (!running.compareAndSet(true, false)) emptyList()
            else activeSockets.toList().also { activeSockets.clear() }
        }
        runCatching { serverSocket.close() }
        toClose.forEach { runCatching { it.close() } }
        acceptThread.interrupt()
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (error: IOException) {
                if (running.get()) recordError("accept: ${error.message}")
                return
            }
            val registered = synchronized(lock) {
                if (!running.get()) false else {
                    connectionCount += 1
                    activeSockets.add(socket)
                    true
                }
            }
            if (!registered) {
                runCatching { socket.close() }
                return
            }
            Thread({ handleConnection(socket) }, "LocalRtmpSink-$port-${socket.port}").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 0
            val input = DataInputStream(socket.getInputStream().buffered())
            val output = DataOutputStream(socket.getOutputStream().buffered())
            performHandshake(input, output)
            ChunkSession(input, output).readLoop()
        } catch (error: EOFException) {
            // Only EOF cleanly between complete messages stops in readNextChunk(); anything here is truncated.
            if (running.get()) recordError("truncated: ${error.message ?: "unexpected EOF"}")
        } catch (error: IOException) {
            if (running.get()) recordError("io: ${error.message}")
        } catch (error: Exception) {
            recordError("protocol: ${error.message ?: error.javaClass.simpleName}")
        } finally {
            synchronized(lock) { activeSockets.remove(socket) }
            runCatching { socket.close() }
        }
    }

    private fun performHandshake(input: DataInputStream, output: DataOutputStream) {
        val c0 = input.readUnsignedByte()
        if (c0 != 3) throw IOException("Unexpected RTMP version $c0")
        val c1 = ByteArray(HANDSHAKE_SIZE).also(input::readFully)

        output.writeByte(3)
        output.write(ByteArray(HANDSHAKE_SIZE)) // S1
        output.write(c1) // S2 echoes C1
        output.flush()
        input.readFully(ByteArray(HANDSHAKE_SIZE)) // C2
    }

    private fun recordError(message: String) {
        // Keep the first failure so teardown IOExceptions never mask an earlier protocol/key error.
        synchronized(lock) { if (lastError == null) lastError = message }
    }

    private inner class ChunkSession(
        private val input: DataInputStream,
        private val output: DataOutputStream,
    ) {
        private var inboundChunkSize = 128
        private val outboundChunkSize = 4096
        private val chunks = mutableMapOf<Int, ChunkState>()

        fun readLoop() {
            writeMessage(2, MSG_SET_CHUNK_SIZE, 0, byteArrayOf(0, 0, 0x10, 0)) // 4096
            while (running.get() && readNextChunk()) {
                // Chunk dispatched in readNextChunk.
            }
        }

        private fun readNextChunk(): Boolean {
            val first = input.read()
            if (first == -1) {
                if (chunks.values.any { it.payload != null }) throw EOFException("Incomplete RTMP message")
                return false
            }
            val fmt = (first ushr 6) and 0x03
            val csid = when (val low = first and 0x3f) {
                0 -> 64 + input.readUnsignedByte()
                1 -> 64 + input.readUnsignedByte() + (input.readUnsignedByte() shl 8)
                else -> low
            }
            val state = chunks.getOrPut(csid) { ChunkState() }
            val ts24 = if (fmt <= 2) readU24(input) else 0L
            val hasExtTs = fmt <= 2 && ts24 == EXTENDED_TS

            when (fmt) {
                0 -> {
                    state.messageLength = readU24(input).toInt()
                    state.messageType = input.readUnsignedByte()
                    state.streamId = readIntLE(input)
                    state.timestamp = if (hasExtTs) readU32(input) else ts24
                    state.timestampDelta = 0
                    state.extendedTimestamp = hasExtTs
                    state.startMessage()
                }
                1 -> {
                    require(state.hasHeader) { "Chunk type 1 before type 0" }
                    state.messageLength = readU24(input).toInt()
                    state.messageType = input.readUnsignedByte()
                    val delta = if (hasExtTs) readU32(input) else ts24
                    state.timestampDelta = delta
                    state.timestamp += delta
                    state.extendedTimestamp = hasExtTs
                    state.startMessage()
                }
                2 -> {
                    require(state.hasHeader) { "Chunk type 2 before type 0" }
                    val delta = if (hasExtTs) readU32(input) else ts24
                    state.timestampDelta = delta
                    state.timestamp += delta
                    state.extendedTimestamp = hasExtTs
                    state.startMessage()
                }
                3 -> {
                    require(state.hasHeader) { "Chunk type 3 before type 0" }
                    if (state.extendedTimestamp) readU32(input)
                    if (state.payload == null || state.bytesRead >= state.messageLength) {
                        state.timestamp += state.timestampDelta
                        state.startMessage()
                    }
                }
            }

            require(state.messageLength in 0..MAX_MSG_SIZE) { "RTMP message too large: ${state.messageLength}" }
            val toRead = min(inboundChunkSize, state.messageLength - state.bytesRead)
            if (toRead > 0) {
                val buf = ByteArray(toRead)
                input.readFully(buf)
                state.payload!!.write(buf)
                state.bytesRead += toRead
            }
            if (state.bytesRead == state.messageLength) {
                val payload = state.payload?.toByteArray() ?: ByteArray(0)
                state.payload = null
                state.bytesRead = 0
                onMessage(state.messageType, state.timestamp, state.streamId, payload)
            }
            return true
        }

        private fun onMessage(type: Int, timestamp: Long, streamId: Int, payload: ByteArray) {
            when (type) {
                MSG_SET_CHUNK_SIZE -> if (payload.size >= 4) {
                    val size = DataInputStream(ByteArrayInputStream(payload)).readInt() and 0x7fffffff
                    if (size > 0) inboundChunkSize = size
                }
                MSG_VIDEO -> handleVideo(payload, timestamp)
                MSG_DATA_AMF0 -> handleData(payload)
                MSG_COMMAND_AMF0 -> handleCommand(payload, streamId)
            }
        }

        private fun handleCommand(payload: ByteArray, streamId: Int) {
            val values = try {
                decodeAmf0(payload)
            } catch (error: Exception) {
                recordError("amf0-command: ${error.javaClass.simpleName}: ${error.message}")
                return
            }
            val cmd = values.getOrNull(0) as? String ?: return
            val txId = (values.getOrNull(1) as? Double) ?: 0.0
            when (cmd) {
                "connect" -> writeCommand(
                    0,
                    "_result",
                    txId,
                    mapOf("fmsVer" to "FMS/3,0,1,123", "capabilities" to 31.0),
                    mapOf("level" to "status", "code" to "NetConnection.Connect.Success", "description" to "Connection succeeded.", "objectEncoding" to 0.0),
                )
                "createStream" -> writeCommand(0, "_result", txId, null, 1.0)
                "publish" -> {
                    val key = values.getOrNull(3) as? String
                    if (key != streamKey) {
                        recordError("publish key mismatch: expected '$streamKey', got '$key'")
                        writeCommand(streamId, "onStatus", 0.0, null, mapOf("level" to "error", "code" to "NetStream.Publish.BadName", "description" to "Stream key mismatch"))
                        return
                    }
                    synchronized(lock) {
                        publishCount += 1
                        publishedStreamNames.add(key)
                    }
                    writeCommand(streamId, "onStatus", 0.0, null, mapOf("level" to "status", "code" to "NetStream.Publish.Start", "description" to "Start publishing"))
                }
            }
        }

        private fun handleData(payload: ByteArray) {
            val values = try {
                decodeAmf0(payload)
            } catch (error: Exception) {
                recordError("amf0-data: ${error.javaClass.simpleName}: ${error.message}")
                return
            }
            val idx = if (values.getOrNull(0) == "@setDataFrame") 1 else 0
            if (values.getOrNull(idx) != "onMetaData") return
            val props = values.getOrNull(idx + 1) as? Map<*, *> ?: return
            synchronized(lock) {
                metadata = props.entries.associate { (k, v) -> k.toString() to v }
            }
        }

        private fun handleVideo(payload: ByteArray, timestamp: Long) {
            if (payload.size < 2) return
            val codecId = payload[0].toInt() and 0x0f
            val packetType = payload[1].toInt() and 0xff
            if (codecId != 7) return

            synchronized(lock) {
                when (packetType) {
                    0 -> {
                        val prev = sequenceHeaderPayload
                        if (prev != null && !prev.contentEquals(payload)) {
                            sequenceHeaderChangeCount += 1
                        }
                        sequenceHeaderPayload = payload.copyOf()
                        sequenceHeader = AvcConfigParser.parse(payload)
                    }
                    1 -> {
                        val keyFrame = AvcFrameValidator.isKeyFrame(payload)
                        val index = videoFrameCount
                        videoFrameCount += 1
                        if (videoFrames.size >= MAX_STORED_FRAMES) videoFrames.removeFirst()
                        videoFrames.addLast(VideoFrame(index, timestamp, keyFrame, payload.copyOf()))
                    }
                }
            }
        }

        private fun writeCommand(streamId: Int, vararg args: Any?) {
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { dos -> args.forEach { writeAmf0(dos, it) } }
            writeMessage(3, MSG_COMMAND_AMF0, streamId, out.toByteArray())
        }

        private fun writeMessage(csid: Int, type: Int, streamId: Int, payload: ByteArray) {
            synchronized(output) {
                var offset = 0
                var first = true
                while (first || offset < payload.size) {
                    if (first) {
                        output.writeByte(csid)
                        writeU24(output, 0)
                        writeU24(output, payload.size)
                        output.writeByte(type)
                        writeIntLE(output, streamId)
                    } else {
                        output.writeByte(0xc0 or csid)
                    }
                    val size = min(outboundChunkSize, payload.size - offset)
                    output.write(payload, offset, size)
                    offset += size
                    first = false
                }
                output.flush()
            }
        }
    }

    private class ChunkState {
        var timestamp = 0L
        var timestampDelta = 0L
        var messageLength = 0
        var messageType = -1
        var streamId = 0
        var extendedTimestamp = false
        var payload: ByteArrayOutputStream? = null
        var bytesRead = 0
        val hasHeader: Boolean get() = messageLength >= 0 && messageType >= 0
        fun startMessage() {
            payload = ByteArrayOutputStream(messageLength)
            bytesRead = 0
        }
    }

    private companion object {
        const val HANDSHAKE_SIZE = 1536
        const val MAX_MSG_SIZE = 32 * 1024 * 1024
        const val MAX_STORED_FRAMES = 600
        const val EXTENDED_TS = 0xFFFFFFL
        const val MSG_SET_CHUNK_SIZE = 1
        const val MSG_VIDEO = 9
        const val MSG_DATA_AMF0 = 18
        const val MSG_COMMAND_AMF0 = 20

        fun readU24(input: DataInputStream): Long =
            (input.readUnsignedByte().toLong() shl 16) or
                (input.readUnsignedByte().toLong() shl 8) or
                input.readUnsignedByte().toLong()

        fun readU32(input: DataInputStream): Long = input.readInt().toLong() and 0xffffffffL

        fun readIntLE(input: DataInputStream): Int =
            input.readUnsignedByte() or
                (input.readUnsignedByte() shl 8) or
                (input.readUnsignedByte() shl 16) or
                (input.readUnsignedByte() shl 24)

        fun writeU24(output: DataOutputStream, value: Int) {
            output.writeByte((value ushr 16) and 0xff)
            output.writeByte((value ushr 8) and 0xff)
            output.writeByte(value and 0xff)
        }

        fun writeIntLE(output: DataOutputStream, value: Int) {
            output.writeByte(value and 0xff)
            output.writeByte((value ushr 8) and 0xff)
            output.writeByte((value ushr 16) and 0xff)
            output.writeByte((value ushr 24) and 0xff)
        }

        fun writeAmf0(out: DataOutputStream, value: Any?) {
            when (value) {
                null -> out.writeByte(0x05)
                is Double -> {
                    out.writeByte(0x00)
                    out.writeDouble(value)
                }
                is String -> {
                    val bytes = value.toByteArray(StandardCharsets.UTF_8)
                    out.writeByte(0x02)
                    out.writeShort(bytes.size)
                    out.write(bytes)
                }
                is Map<*, *> -> {
                    out.writeByte(0x03)
                    value.forEach { (k, v) ->
                        val keyBytes = k.toString().toByteArray(StandardCharsets.UTF_8)
                        out.writeShort(keyBytes.size)
                        out.write(keyBytes)
                        writeAmf0(out, v)
                    }
                    out.writeShort(0)
                    out.writeByte(0x09)
                }
                else -> writeAmf0(out, value.toString())
            }
        }

        fun decodeAmf0(payload: ByteArray): List<Any?> {
            val input = DataInputStream(ByteArrayInputStream(payload))
            val values = mutableListOf<Any?>()
            while (input.available() > 0) values.add(readAmf0Value(input))
            return values
        }

        fun readAmf0Value(input: DataInputStream): Any? = when (val marker = input.readUnsignedByte()) {
            0x00 -> input.readDouble()
            0x01 -> input.readUnsignedByte() != 0
            0x02 -> ByteArray(input.readUnsignedShort()).also(input::readFully).toString(StandardCharsets.UTF_8)
            0x03 -> readAmf0Object(input)
            0x05, 0x06 -> null
            0x08 -> {
                input.readInt() // ECMA array count hint
                readAmf0Object(input)
            }
            0x0c -> ByteArray(input.readInt()).also(input::readFully).toString(StandardCharsets.UTF_8)
            else -> throw IOException("Unsupported AMF0 marker 0x${marker.toString(16)}")
        }

        fun readAmf0Object(input: DataInputStream): Map<String, Any?> {
            val props = LinkedHashMap<String, Any?>()
            while (true) {
                val len = input.readUnsignedShort()
                if (len == 0) {
                    val end = input.readUnsignedByte()
                    if (end == 0x09) return props
                    throw IOException("Malformed AMF0 object end marker $end")
                }
                val key = ByteArray(len).also(input::readFully).toString(StandardCharsets.UTF_8)
                props[key] = readAmf0Value(input)
            }
        }
    }
}
