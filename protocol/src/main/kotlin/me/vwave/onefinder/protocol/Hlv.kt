package me.vwave.onefinder.protocol

/** One handle-length-value record, the framing used by every Chipolo ONE message. */
class Hlv(val handle: Int, val value: ByteArray) {
    companion object {
        fun encode(vararg records: Hlv): ByteArray =
            records.fold(byteArrayOf()) { bytes, record ->
                bytes + byteArrayOf(record.handle.toByte(), record.value.size.toByte()) + record.value
            }

        fun decode(bytes: ByteArray): List<Hlv> = buildList {
            var offset = 0
            while (offset < bytes.size) {
                if (offset + 2 > bytes.size) throw ProtocolException("Truncated record header")
                val handle = bytes[offset].toInt() and 0xFF
                val end = offset + 2 + (bytes[offset + 1].toInt() and 0xFF)
                if (end > bytes.size) throw ProtocolException("Truncated value for handle $handle")
                add(Hlv(handle, bytes.copyOfRange(offset + 2, end)))
                offset = end
            }
        }
    }
}
