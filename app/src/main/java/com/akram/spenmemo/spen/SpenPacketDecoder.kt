package com.akram.spenmemo.spen

/**
 * Raw decoded S Pen BLE `BUTTON_EVENT` packet events.
 * Pure Kotlin (no Android framework dependencies) for deterministic JVM unit testing.
 */
sealed class SpenPacket {
    data object ButtonDown : SpenPacket()
    data object ButtonUp : SpenPacket()
    data class Motion(val dx: Int, val dy: Int) : SpenPacket()
}

/**
 * Pure Kotlin decoder for S Pen `BUTTON_EVENT` (`6c290d2e-...`) GATT notifications.
 *
 * Framing verified against live S23 Ultra captures:
 * - Single sub-event OR batched container `0xF0 <count>` + `<count>` sub-events.
 * - `0x03` (1 byte): [SpenPacket.ButtonDown]
 * - `0x00` (6 bytes: `00 00 00 00 00 <seq>`): [SpenPacket.ButtonUp]
 * - `0x0F` / `0x8F` (6 bytes: `<hdr> <dx_lo> <dx_hi> <dy_lo> <dy_hi> <seq>`):
 *   2D sensor-fused IMU delta while button is held (`+dx` right, `-dy` up, `+dy` down).
 * - `0x0E` / `0x8E` (6 bytes): post-release motion tail — cleanly skipped (ignored).
 * - `0xFF ...`: debug/calibration frame — cleanly ignored.
 */
object SpenPacketDecoder {

    private const val HEADER_BATCH = 0xF0
    private const val HEADER_BUTTON_UP = 0x00
    private const val HEADER_BUTTON_DOWN = 0x03
    private const val HEADER_MOTION_HELD_A = 0x0F
    private const val HEADER_MOTION_HELD_B = 0x8F
    private const val HEADER_MOTION_TAIL_A = 0x0E
    private const val HEADER_MOTION_TAIL_B = 0x8E
    private const val HEADER_DEBUG = 0xFF
    private const val RECORD_SIZE = 6

    fun decode(bytes: ByteArray): List<SpenPacket> {
        if (bytes.isEmpty()) return emptyList()
        val out = ArrayList<SpenPacket>(4)
        if (bytes.unsignedByte(0) != HEADER_BATCH) {
            decodeAt(bytes, 0, out)
            return out
        }
        if (bytes.size < 2) return emptyList()
        val count = bytes.unsignedByte(1)
        var offset = 2
        repeat(count) {
            if (offset >= bytes.size) return out
            offset += decodeAt(bytes, offset, out)
        }
        return out
    }

    private fun decodeAt(bytes: ByteArray, offset: Int, out: MutableList<SpenPacket>): Int {
        val header = bytes.unsignedByte(offset)
        return when (header) {
            HEADER_BUTTON_DOWN -> {
                out.add(SpenPacket.ButtonDown)
                1
            }

            HEADER_BUTTON_UP -> {
                out.add(SpenPacket.ButtonUp)
                RECORD_SIZE
            }

            HEADER_MOTION_HELD_A, HEADER_MOTION_HELD_B -> {
                if (offset + 4 < bytes.size) {
                    out.add(
                        SpenPacket.Motion(
                            dx = bytes.int16LittleEndian(offset + 1),
                            dy = bytes.int16LittleEndian(offset + 3)
                        )
                    )
                }
                RECORD_SIZE
            }

            HEADER_MOTION_TAIL_A, HEADER_MOTION_TAIL_B -> {
                // Post-release motion tail: ignore without breaking subsequent records in a 0xF0 batch.
                RECORD_SIZE
            }

            HEADER_DEBUG -> {
                // Debug/calibration frame (FF 01/03/04 ...): discard rest of frame cleanly.
                bytes.size - offset
            }

            else -> {
                // Unknown opcode: stop parsing this frame safely.
                bytes.size - offset
            }
        }
    }

    /**
     * Decodes little-endian `FIRMWARE_VERSION` bytes (e.g. `43 00` -> `"0043"`).
     */
    fun decodeFirmwareVersion(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * 2)
        for (i in bytes.size - 1 downTo 0) {
            val v = bytes[i].toInt() and 0xFF
            val hi = HEX_CHARS[v ushr 4]
            val lo = HEX_CHARS[v and 0x0F]
            sb.append(hi).append(lo)
        }
        return sb.toString()
    }

    private fun ByteArray.unsignedByte(index: Int): Int = this[index].toInt() and 0xFF

    private fun ByteArray.int16LittleEndian(index: Int): Int =
        (unsignedByte(index) or (unsignedByte(index + 1) shl 8)).toShort().toInt()

    private const val HEX_CHARS = "0123456789abcdef"
}
