package me.vwave.onefinder.protocol

/** One handle-length-value record, the framing used by every Chipolo ONE message. */
class Hlv(val handle: Int, val value: ByteArray) {
    companion object {
        fun encode(vararg records: Hlv): ByteArray =
            records.fold(byteArrayOf()) { bytes, record ->
                bytes + byteArrayOf(record.handle.toByte(), record.value.size.toByte()) + record.value
            }

        fun decode(bytes: ByteArray): List<Hlv> {
            val records = decodeComplete(bytes)
            if (records.sumOf { 2 + it.value.size } != bytes.size) throw ProtocolException("Truncated record")
            return records
        }

        /**
         * Leaves out a record that was cut off. A Bluetooth notification only carries what fits in
         * one packet, and losing the end of one is no reason to drop the connection.
         */
        fun decodeComplete(bytes: ByteArray): List<Hlv> = buildList {
            var offset = 0
            while (offset + 2 <= bytes.size) {
                val end = offset + 2 + (bytes[offset + 1].toInt() and 0xFF)
                if (end > bytes.size) break
                add(Hlv(bytes[offset].toInt() and 0xFF, bytes.copyOfRange(offset + 2, end)))
                offset = end
            }
        }
    }
}
