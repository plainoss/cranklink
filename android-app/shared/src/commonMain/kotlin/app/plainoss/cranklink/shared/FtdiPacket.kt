package app.plainoss.cranklink.shared

/**
 * Strips the two-byte FTDI status header from each 64-byte USB bulk IN packet
 * and checks UART line error bits (matching `src/native_usb.rs`).
 */
fun stripFtdiStatus(bytes: ByteArray, length: Int = bytes.size): ByteArray {
    require(length in 0..bytes.size) { "FTDI transfer length out of bounds: $length/${bytes.size}" }
    if (length == 0) return ByteArray(0)
    val out = ByteArray(length)
    var written = 0
    var offset = 0
    while (offset < length) {
        val packetEnd = minOf(offset + 64, length)
        val packetLen = packetEnd - offset
        require(packetLen >= 2) { "truncated FTDI status header" }
        val lineStatus = bytes[offset + 1].toInt() and 0xFF
        require((lineStatus and 0x1E) == 0) {
            "FTDI UART line error ${lineStatus.toString(16).uppercase().padStart(2, '0')}"
        }
        val payloadLen = packetLen - 2
        if (payloadLen > 0) {
            bytes.copyInto(out, destinationOffset = written, startIndex = offset + 2, endIndex = packetEnd)
            written += payloadLen
        }
        offset = packetEnd
    }
    return out.copyOf(written)
}
