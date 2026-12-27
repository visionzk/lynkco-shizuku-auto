package io.github.lkyauto.lynkco.protocol

import java.security.SecureRandom

/**
 * Independent, clean-room pure Kotlin implementation of RFC 7748 X25519 (Curve25519 ECDH).
 * Required because minSdk = 29 (Android 10-12) lacks standard JCA X25519 KeyPairGenerator / KeyAgreement.
 *
 * Uses constant-time 16-limb (radix 2^16) arithmetic over F_p (p = 2^255 - 19) with a branchless
 * Montgomery ladder and Fermat's little theorem inversion.
 */
object X25519Pure {
    const val KEY_SIZE: Int = 32
    private const val A24: Long = 121665L

    private val BASEPOINT_U: ByteArray = ByteArray(KEY_SIZE).apply { this[0] = 9 }

    fun generateKeyPair(random: SecureRandom = SecureRandom()): Pair<ByteArray, ByteArray> {
        val priv = ByteArray(KEY_SIZE)
        random.nextBytes(priv)
        clampScalarInPlace(priv)
        val pub = publicFromPrivate(priv)
        return priv to pub
    }

    fun publicFromPrivate(priv: ByteArray): ByteArray {
        require(priv.size == KEY_SIZE) { "X25519 private key must be 32 bytes" }
        return scalarMult(priv, BASEPOINT_U)
    }

    fun x25519(priv: ByteArray, pub: ByteArray): ByteArray {
        require(priv.size == KEY_SIZE) { "X25519 private key must be 32 bytes" }
        require(pub.size == KEY_SIZE) { "X25519 public key must be 32 bytes" }
        val shared = scalarMult(priv, pub)
        if (isAllZeroConstantTime(shared)) {
            shared.fill(0)
            throw IllegalArgumentException("Low-order X25519 public key rejected (all-zero shared secret)")
        }
        return shared
    }

    fun clampScalarInPlace(scalar: ByteArray) {
        require(scalar.size == KEY_SIZE) { "X25519 scalar must be 32 bytes" }
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = (scalar[31].toInt() and 127).toByte()
        scalar[31] = (scalar[31].toInt() or 64).toByte()
    }

    /**
     * Raw RFC 7748 X25519 scalar multiplication without rejecting all-zero outputs
     * (exposed internally for RFC 7748 test vectors or low-order checks).
     */
    internal fun scalarMult(scalar: ByteArray, uBytes: ByteArray): ByteArray {
        require(scalar.size == KEY_SIZE) { "Scalar must be 32 bytes" }
        require(uBytes.size == KEY_SIZE) { "u-coordinate must be 32 bytes" }

        val k = scalar.copyOf()
        clampScalarInPlace(k)

        val x1 = LongArray(16)
        unpack25519(x1, uBytes)

        val x2 = LongArray(16).apply { this[0] = 1L }
        val z2 = LongArray(16)
        val x3 = x1.copyOf()
        val z3 = LongArray(16).apply { this[0] = 1L }

        val a = LongArray(16)
        val aa = LongArray(16)
        val b = LongArray(16)
        val bb = LongArray(16)
        val e = LongArray(16)
        val c = LongArray(16)
        val d = LongArray(16)
        val da = LongArray(16)
        val cb = LongArray(16)
        val t0 = LongArray(16)
        val t1 = LongArray(16)

        var swap = 0L
        try {
            for (pos in 254 downTo 0) {
                val kt = ((k[pos ushr 3].toInt() ushr (pos and 7)) and 1).toLong()
                swap = swap xor kt
                cswap(swap, x2, x3)
                cswap(swap, z2, z3)
                swap = kt

                add(a, x2, z2)
                square(aa, a)
                sub(b, x2, z2)
                square(bb, b)
                sub(e, aa, bb)

                add(c, x3, z3)
                sub(d, x3, z3)
                mul(da, d, a)
                mul(cb, c, b)

                add(t0, da, cb)
                square(x3, t0)

                sub(t0, da, cb)
                square(t1, t0)
                mul(z3, x1, t1)

                mul(x2, aa, bb)

                mulA24(t0, e)
                add(t1, aa, t0)
                mul(z2, e, t1)
            }

            cswap(swap, x2, x3)
            cswap(swap, z2, z3)

            val z2Inv = LongArray(16)
            inv25519(z2Inv, z2)
            val resultField = LongArray(16)
            mul(resultField, x2, z2Inv)

            val out = ByteArray(KEY_SIZE)
            pack25519(out, resultField)
            return out
        } finally {
            k.fill(0)
            x2.fill(0)
            z2.fill(0)
            x3.fill(0)
            z3.fill(0)
            a.fill(0)
            aa.fill(0)
            b.fill(0)
            bb.fill(0)
            e.fill(0)
            c.fill(0)
            d.fill(0)
            da.fill(0)
            cb.fill(0)
            t0.fill(0)
            t1.fill(0)
        }
    }

    private fun isAllZeroConstantTime(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) {
            acc = acc or (b.toInt() and 0xff)
        }
        return acc == 0
    }

    private fun unpack25519(o: LongArray, n: ByteArray) {
        for (i in 0 until 16) {
            val lo = n[2 * i].toInt() and 0xff
            val hi = n[2 * i + 1].toInt() and 0xff
            o[i] = lo.toLong() or (hi.toLong() shl 8)
        }
        // RFC 7748 Section 5: mask bit 255 of u-coordinate
        o[15] = o[15] and 0x7fffL
    }

    private fun carry25519(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            if (i < 15) {
                o[i + 1] += c - 1L
            } else {
                o[0] += 38L * (c - 1L)
            }
            o[i] -= c shl 16
        }
    }

    private fun cswap(swap: Long, p: LongArray, q: LongArray) {
        val mask = -swap
        for (i in 0 until 16) {
            val t = mask and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) {
            o[i] = a[i] + b[i]
        }
    }

    private fun sub(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) {
            o[i] = a[i] - b[i]
        }
    }

    private fun mulA24(o: LongArray, a: LongArray) {
        for (i in 0 until 16) {
            o[i] = a[i] * A24
        }
        carry25519(o)
        carry25519(o)
        carry25519(o)
    }

    private fun mul(o: LongArray, a: LongArray, b: LongArray) {
        val t = LongArray(31)
        for (i in 0 until 16) {
            val ai = a[i]
            for (j in 0 until 16) {
                t[i + j] += ai * b[j]
            }
        }
        for (i in 0 until 15) {
            t[i] += 38L * t[i + 16]
        }
        for (i in 0 until 16) {
            o[i] = t[i]
        }
        carry25519(o)
        carry25519(o)
        carry25519(o)
    }

    private fun square(o: LongArray, a: LongArray) {
        mul(o, a, a)
    }

    private fun inv25519(o: LongArray, input: LongArray) {
        val c = input.copyOf()
        for (a in 253 downTo 0) {
            square(c, c)
            if (a != 2 && a != 4) {
                mul(c, c, input)
            }
        }
        c.copyInto(o)
    }

    private fun pack25519(o: ByteArray, n: LongArray) {
        val t = n.copyOf()
        carry25519(t)
        carry25519(t)
        carry25519(t)

        val m = LongArray(16)
        repeat(2) {
            m[0] = t[0] - 0xffedL
            for (i in 1 until 15) {
                m[i] = t[i] - 0xffffL - ((m[i - 1] shr 16) and 1L)
                m[i - 1] = m[i - 1] and 0xffffL
            }
            m[15] = t[15] - 0x7fffL - ((m[14] shr 16) and 1L)
            val b = (m[15] shr 16) and 1L
            m[14] = m[14] and 0xffffL
            cswap(1L - b, t, m)
        }

        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xffL).toByte()
            o[2 * i + 1] = ((t[i] shr 8) and 0xffL).toByte()
        }
    }
}
