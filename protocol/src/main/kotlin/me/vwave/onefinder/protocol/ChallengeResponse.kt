package me.vwave.onefinder.protocol

import java.util.zip.CRC32
import kotlin.experimental.xor

/** Proves knowledge of the pairing key: a 4-byte challenge becomes a 6-byte response. */
internal object ChallengeResponse {
    fun compute(version: ProtocolVersion, challenge: ByteArray, key: PairingKey): ByteArray {
        if (challenge.size != 4) throw ProtocolException("Challenge has ${challenge.size} bytes, expected 4")
        return when (version) {
            ProtocolVersion.V3 -> v3(challenge, key.bytes)
            ProtocolVersion.V4 -> v4(challenge, key.bytes)
        }
    }

    private fun v3(c: ByteArray, k: ByteArray) = byteArrayOf(
        c[0] xor k[3],
        c[1],
        c[2] xor k[11] xor k[4],
        c[3] xor k[5],
        k[13] xor k[6],
        k[7],
    )

    private fun v4(c: ByteArray, k: ByteArray): ByteArray {
        val crc = CRC32().apply { update(k) }.value
        val h = ByteArray(4) { (crc shr (8 * it)).toByte() }
        return byteArrayOf(
            c[0] xor h[0],
            h[0] xor c[1] xor h[3],
            c[2] xor h[1] xor c[1],
            h[1] xor c[3],
            h[3] xor h[2],
            h[2] xor c[3],
        )
    }
}
