package com.example.soop

import java.util.UUID

/** Experimental codec. No Bluetooth writes are performed here. */
object SoopProtocol {
    val primaryService = UUID.fromString("be940000-7333-be46-b7ae-689e71722bd5")
    val primaryCommand = UUID.fromString("be940001-7333-be46-b7ae-689e71722bd5")
    val primaryData = UUID.fromString("be940003-7333-be46-b7ae-689e71722bd5")
    val secondaryService = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb")
    val secondaryWrite = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb")
    val secondaryNotify = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb")

    // Candidate CRC algorithm; must be checked against original capture.
    fun crc16(bytes: ByteArray): Int {
        var crc = 0xffff
        for (b in bytes) {
            crc = crc xor ((b.toInt() and 255) shl 8)
            repeat(8) {
                crc = (if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1) and 0xffff
            }
        }
        return crc
    }

    data class Frame(val group: Int, val command: Int, val payload: ByteArray)

    fun decodeCandidate(bytes: ByteArray): Frame? {
        if (bytes.size < 6) return null
        fun u(i: Int) = bytes[i].toInt() and 255
        if ((u(2) or (u(3) shl 8)) != bytes.size) return null
        val expected = u(bytes.size - 2) or (u(bytes.size - 1) shl 8)
        if (crc16(bytes.copyOfRange(0, bytes.size - 2)) != expected) return null
        return Frame(u(0), u(1), bytes.copyOfRange(4, bytes.size - 2))
    }
}
