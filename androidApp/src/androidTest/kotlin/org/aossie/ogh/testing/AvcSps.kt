package org.aossie.ogh.testing

import java.io.ByteArrayOutputStream

/** Decoded AVC decoder configuration record and SPS dimensions. */
data class AvcConfigInfo(
    val width: Int,
    val height: Int,
    val sps: ByteArray,
    val pps: ByteArray,
) {
    fun copyBytes(): AvcConfigInfo = copy(sps = sps.copyOf(), pps = pps.copyOf())

    override fun equals(other: Any?): Boolean =
        other is AvcConfigInfo &&
            width == other.width &&
            height == other.height &&
            sps.contentEquals(other.sps) &&
            pps.contentEquals(other.pps)

    override fun hashCode(): Int {
        var result = 31 * width + height
        result = 31 * result + sps.contentHashCode()
        result = 31 * result + pps.contentHashCode()
        return result
    }
}

/**
 * Parses FLV AVC sequence headers (`AVCPacketType == 0`) to pull out the SPS/PPS and
 * decoded frame dimensions without spinning up a full H.264 decoder. Test-only, and
 * expects 4-byte AVCC NALU lengths from RootEncoder/MediaCodec.
 *
 * Specs for cross-checking offsets and bit fields:
 * - FLV v10 (Annex E.4.3.1 `AVCVIDEOPACKET`):
 *   https://github.com/veovera/enhanced-rtmp/blob/main/docs/legacy/video-file-format-v10-0-spec.pdf
 * - ITU-T H.264 (sec. 7.3.2.1.1 SPS, sec. 9.1 Exp-Golomb, Table 6-1 crop scaling):
 *   https://www.itu.int/rec/T-REC-H.264/en
 * - ISO/IEC 14496-15 (sec. 5.2.4.1 `AVCDecoderConfigurationRecord`)
 */
internal object AvcConfigParser {

    fun parse(flvPayload: ByteArray): AvcConfigInfo? = runCatching {
        if (flvPayload.size < 11) return null  // 11 - min size for FLV video tag headers + AVC seq confirmation record
        if ((flvPayload[0].toInt() and 0x0f) != 7 || (flvPayload[1].toInt() and 0xff) != 0) return null

        // -------- Byte Stream Reading Helpers -------- //
        var pos = 5
        fun u8(): Int {
            require(pos < flvPayload.size)
            return flvPayload[pos++].toInt() and 0xff
        }
        fun u16(): Int = (u8() shl 8) or u8()
        fun bytes(len: Int): ByteArray {
            require(len >= 0 && len <= flvPayload.size - pos)
            return flvPayload.copyOfRange(pos, pos + len).also { pos += len }
        }

        // -------- Extracting SPS and PPS from AVCDecoderConfigurationRecord ---------- //
        pos += 4 // configurationVersion, profile, compatibility, level
        if ((u8() and 0x03) != 3) return null // Require 4-byte NALU length prefix.
        val spsCount = u8() and 0x1f
        if (spsCount == 0) return null
        val sps = (0 until spsCount).map { bytes(u16()) }.first()
        val ppsCount = u8()
        if (sps.isEmpty() || ppsCount == 0) return null
        val pps = (0 until ppsCount).map { bytes(u16()) }.first()
        if (pps.isEmpty()) return null
        val (width, height) = parseSpsDimensions(sps) ?: return null
        AvcConfigInfo(width, height, sps, pps)
    }.getOrNull()

    private fun parseSpsDimensions(sps: ByteArray): Pair<Int, Int>? = runCatching {
        val bits = BitReader(unescapeRbsp(sps))
        val nalHeader = bits.readBits(8)
        require((nalHeader and 0x80) == 0 && (nalHeader and 0x1f) == 7)
        val profileIdc = bits.readBits(8)
        bits.readBits(16) // constraint_set flags + level_idc
        bits.readUe() // seq_parameter_set_id

        var chromaFormat = 1
        var separateColourPlane = 0
        if (profileIdc in HIGH_PROFILE_IDS) {
            chromaFormat = bits.readUe()
            if (chromaFormat == 3) separateColourPlane = bits.readBit()
            bits.readUe()
            bits.readUe()
            bits.readBit()
            if (bits.readBit() == 1) skipScalingLists(bits, if (chromaFormat != 3) 8 else 12)
        }

        bits.readUe() // log2_max_frame_num_minus4
        when (bits.readUe()) {
            0 -> bits.readUe()
            1 -> {
                bits.readBit()
                bits.readSe()
                bits.readSe()
                repeat(bits.readUe()) { bits.readSe() }
            }
        }
        bits.readUe() // max_num_ref_frames
        bits.readBit() // gaps_in_frame_num_value_allowed_flag

        val widthInMbs = bits.readUe() + 1
        val heightInMapUnits = bits.readUe() + 1
        val frameMbsOnly = bits.readBit()
        if (frameMbsOnly == 0) bits.readBit()
        bits.readBit() // direct_8x8_inference

        var cropLeft = 0
        var cropRight = 0
        var cropTop = 0
        var cropBottom = 0
        if (bits.readBit() == 1) {
            cropLeft = bits.readUe()
            cropRight = bits.readUe()
            cropTop = bits.readUe()
            cropBottom = bits.readUe()
        }

        val chromaArrayType = if (separateColourPlane == 0) chromaFormat else 0
        val cropX = if (chromaArrayType == 1 || chromaArrayType == 2) 2 else 1
        val cropY = (2 - frameMbsOnly) * if (chromaArrayType == 1) 2 else 1
        val width = widthInMbs * 16 - (cropLeft + cropRight) * cropX
        val height = (2 - frameMbsOnly) * heightInMapUnits * 16 - (cropTop + cropBottom) * cropY
        require(width > 0 && height > 0)
        width to height
    }.getOrNull()

    private fun skipScalingLists(bits: BitReader, count: Int) {
        repeat(count) { i ->
            if (bits.readBit() == 1) {
                var last = 8
                var next = 8
                repeat(if (i < 6) 16 else 64) {
                    if (next != 0) next = (last + bits.readSe() + 256) % 256
                    if (next != 0) last = next
                }
            }
        }
    }

    private fun unescapeRbsp(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        var zeros = 0
        for (b in data) {
            val v = b.toInt() and 0xff
            if (zeros >= 2 && v == 0x03) {
                zeros = 0
                continue
            }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0

        fun readBit(): Int {
            require(pos < data.size * 8)
            return ((data[pos / 8].toInt() ushr (7 - pos % 8)) and 1).also { pos += 1 }
        }

        fun readBits(count: Int): Int {
            var v = 0
            repeat(count) { v = (v shl 1) or readBit() }
            return v
        }

        fun readUe(): Int {
            var zeros = 0
            while (readBit() == 0) {
                zeros += 1
                require(zeros <= 31)
            }
            return (1 shl zeros) - 1 + readBits(zeros)
        }

        fun readSe(): Int {
            val v = readUe()
            return if ((v and 1) == 1) (v + 1) / 2 else -(v / 2)
        }
    }

    private val HIGH_PROFILE_IDS = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
}

/** Validates FLV AVCC NALU framing without decoding video. */
internal object AvcFrameValidator {

    fun nalUnitCount(flvPayload: ByteArray): Int? {
        if (flvPayload.size < 6) return null
        if ((flvPayload[0].toInt() and 0x0f) != 7 || (flvPayload[1].toInt() and 0xff) != 1) return null
        var offset = 5
        var count = 0
        while (offset < flvPayload.size) {
            if (offset + 4 > flvPayload.size) return null
            val len = ((flvPayload[offset].toInt() and 0xff) shl 24) or
                ((flvPayload[offset + 1].toInt() and 0xff) shl 16) or
                ((flvPayload[offset + 2].toInt() and 0xff) shl 8) or
                (flvPayload[offset + 3].toInt() and 0xff)
            offset += 4
            if (len <= 0 || len > flvPayload.size - offset) return null
            offset += len
            count += 1
        }
        return count
    }

    fun isKeyFrame(flvPayload: ByteArray): Boolean =
        flvPayload.isNotEmpty() && ((flvPayload[0].toInt() ushr 4) and 0x0f) in setOf(1, 4)
}
