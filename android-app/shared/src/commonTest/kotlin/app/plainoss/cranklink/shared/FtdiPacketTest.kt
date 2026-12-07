package app.plainoss.cranklink.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

class FtdiPacketTest {
    @Test
    fun stripsSingleAndMultiChunkPackets() {
        val statusOnly = byteArrayOf(0x01, 0x60)
        assertContentEquals(byteArrayOf(), stripFtdiStatus(statusOnly))

        val single = byteArrayOf(0x01, 0x60, 0x10, 0x20, 0x30)
        assertContentEquals(byteArrayOf(0x10, 0x20, 0x30), stripFtdiStatus(single))

        val twoChunks = ByteArray(70) { i ->
            when (i) {
                0, 64 -> 0x01
                1, 65 -> 0x60
                else -> (i and 0xFF).toByte()
            }
        }
        val expected = ByteArray(66)
        twoChunks.copyInto(expected, destinationOffset = 0, startIndex = 2, endIndex = 64)
        twoChunks.copyInto(expected, destinationOffset = 62, startIndex = 66, endIndex = 70)
        assertContentEquals(expected, stripFtdiStatus(twoChunks))
    }

    @Test
    fun rejectsTruncatedHeadersAndUartErrors() {
        assertFailsWith<IllegalArgumentException> {
            stripFtdiStatus(byteArrayOf(0x01))
        }
        assertFailsWith<IllegalArgumentException> {
            stripFtdiStatus(ByteArray(65) { i -> if (i % 64 == 1) 0x60 else 0x01 })
        }
        assertFailsWith<IllegalArgumentException> {
            stripFtdiStatus(byteArrayOf(0x01, 0x62, 0xAA.toByte()))
        }
    }
}
