package org.taku.vault

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Arrays
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 6238 / RFC 4226 Time-Based One-Time Password generator (pure JDK crypto). */
internal object VaultTotp {
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    data class Code(val code: String, val remainingSec: Int, val periodSec: Int)

    fun generate(
        base32Secret: String,
        timeMs: Long = System.currentTimeMillis(),
        digits: Int = 6,
        periodSec: Int = 30,
        algorithm: String = "HmacSHA1",
    ): Code {
        val safeDigits = if (digits == 8) 8 else 6
        val safePeriod = periodSec.coerceIn(15, 120)
        val key = decodeBase32(base32Secret)
        if (key.isEmpty()) vaultFail("INVALID_ARGUMENT", "Invalid TOTP secret")
        try {
            val counter = (timeMs / 1000L) / safePeriod.toLong()
            val remaining = safePeriod - ((timeMs / 1000L) % safePeriod.toLong()).toInt()
            val msg = ByteBuffer.allocate(8).putLong(counter).array()
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(key, algorithm))
            val hash = mac.doFinal(msg)
            val offset = hash[hash.size - 1].toInt() and 0x0f
            val binary = ((hash[offset].toInt() and 0x7f) shl 24) or
                ((hash[offset + 1].toInt() and 0xff) shl 16) or
                ((hash[offset + 2].toInt() and 0xff) shl 8) or
                (hash[offset + 3].toInt() and 0xff)
            var mod = 1
            repeat(safeDigits) { mod *= 10 }
            val otp = (binary % mod).toString().padStart(safeDigits, '0')
            return Code(otp, remaining, safePeriod)
        } finally {
            Arrays.fill(key, 0.toByte())
        }
    }

    fun decodeBase32(input: String): ByteArray {
        val cleaned = input.uppercase(Locale.ROOT).replace(" ", "").replace("-", "").trimEnd('=')
        if (cleaned.isEmpty()) return ByteArray(0)
        val out = ByteArray((cleaned.length * 5) / 8)
        var buffer = 0
        var bitsLeft = 0
        var index = 0
        for (ch in cleaned) {
            val value = BASE32_ALPHABET.indexOf(ch)
            if (value < 0) vaultFail("INVALID_ARGUMENT", "Invalid Base32 character in TOTP seed")
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                if (index < out.size) {
                    out[index++] = ((buffer shr bitsLeft) and 0xff).toByte()
                }
            }
        }
        return if (index == out.size) out else out.copyOf(index)
    }
}

/** Cryptographically strong password generator for blind account creation (`items/generate`). */
internal object VaultPasswordGenerator {
    private val rng = SecureRandom()
    private const val UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ"
    private const val LOWER = "abcdefghijkmnopqrstuvwxyz"
    private const val DIGITS = "23456789"
    private const val SYMBOLS = "!@#\$%^&*-_=+"
    private const val ALL = UPPER + LOWER + DIGITS + SYMBOLS

    fun generate(length: Int = 20): String {
        val len = length.coerceIn(14, 64)
        val chars = CharArray(len)
        chars[0] = UPPER[rng.nextInt(UPPER.length)]
        chars[1] = LOWER[rng.nextInt(LOWER.length)]
        chars[2] = DIGITS[rng.nextInt(DIGITS.length)]
        chars[3] = SYMBOLS[rng.nextInt(SYMBOLS.length)]
        for (i in 4 until len) {
            chars[i] = ALL[rng.nextInt(ALL.length)]
        }
        // Fisher-Yates shuffle
        for (i in len - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = chars[i]
            chars[i] = chars[j]
            chars[j] = tmp
        }
        return String(chars).also { Arrays.fill(chars, '\u0000') }
    }
}
