package com.lynkco.carlink.protocol

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JCA implementation of ICCOA CarLink cryptography:
 * - P-256 (secp256r1) ECDH key agreement
 * - SHA256withECDSA authentication signature
 * - HmacSHA256(SHA256(salt || pin)) for PIN-bound identity binding
 * - HKDF-HMACSHA256 deriving 16-byte AES-128 session key
 * - AES/GCM/NoPadding (12-byte IV + 128-bit tag)
 */
object IccoaCrypto {

    private const val CURVE = "secp256r1"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128
    private val random = SecureRandom()

    fun generateEcKeyPair(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec(CURVE), random)
        return kpg.generateKeyPair()
    }

    fun decodeEcKeyPair(publicX509: ByteArray, privatePkcs8: ByteArray): KeyPair {
        val kf = KeyFactory.getInstance("EC")
        val pub = kf.generatePublic(X509EncodedKeySpec(publicX509))
        val priv = kf.generatePrivate(PKCS8EncodedKeySpec(privatePkcs8))
        return KeyPair(pub, priv)
    }

    /** Encodes an EC P-256 public key as raw 64-byte (X || Y) big-endian unsigned coordinates. */
    fun encodeRawPublicKey(pubKey: PublicKey): ByteArray {
        val ecPub = pubKey as ECPublicKey
        val x = toFixedUnsigned32(ecPub.w.affineX)
        val y = toFixedUnsigned32(ecPub.w.affineY)
        return x + y
    }

    /** Decodes raw 64-byte (X || Y) or 65-byte (0x04 || X || Y) P-256 public key. */
    fun decodeRawPublicKey(raw: ByteArray): PublicKey {
        val offset = if (raw.size == 65 && raw[0] == 0x04.toByte()) 1 else 0
        require(raw.size - offset == 64) { "Expected 64 or 65 byte P-256 public key, got ${raw.size}" }
        val x = BigInteger(1, raw.copyOfRange(offset, offset + 32))
        val y = BigInteger(1, raw.copyOfRange(offset + 32, offset + 64))
        val spec = ECPublicKeySpec(ECPoint(x, y), p256Params())
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    /**
     * P-256 [ECParameterSpec] that works on Android 5.1 head units.
     *
     * Several legacy ROMs (e.g. ECARX SX11M / Android 5.1) ship BouncyCastle without an "EC"
     * [AlgorithmParameters] provider, so `AlgorithmParameters.getInstance("EC")` throws
     * `NoSuchAlgorithmException: AlgorithmParameters EC implementation not found` and the whole
     * ICCOA AUTH handshake dies before the ECDH phase. Resolution order:
     *   1. AlgorithmParameters("EC") - normal path on modern Android;
     *   2. parameters read back from a freshly generated P-256 key pair (KeyPairGenerator "EC"
     *      is available on these ROMs, only AlgorithmParameters is missing);
     *   3. hard-coded NIST P-256 domain parameters - no provider dependency at all.
     */
    private val p256ParamsCache: ECParameterSpec by lazy { resolveP256Params() }

    private fun p256Params(): ECParameterSpec = p256ParamsCache

    private fun resolveP256Params(): ECParameterSpec {
        try {
            return AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec(CURVE))
            }.getParameterSpec(ECParameterSpec::class.java)
        } catch (_: Throwable) {
        }
        try {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec(CURVE), random)
            return (kpg.generateKeyPair().public as ECPublicKey).params
        } catch (_: Throwable) {
        }
        return nistP256Params()
    }

    /** NIST P-256 (secp256r1) domain parameters, used when the ROM has no EC provider. */
    private fun nistP256Params(): ECParameterSpec {
        fun h(s: String) = BigInteger(s.replace(" ", ""), 16)
        val p = h("FFFFFFFF 00000001 00000000 00000000 00000000 FFFFFFFF FFFFFFFF FFFFFFFF")
        val a = h("FFFFFFFF 00000001 00000000 00000000 00000000 FFFFFFFF FFFFFFFF FFFFFFFC")
        val b = h("5AC635D8 AA3A93E7 B3EBBD55 769886BC 651D06B0 CC53B0F6 3BCE3C3E 27D2604B")
        val gx = h("6B17D1F2 E12C4247 F8BCE6E5 63A440F2 77037D81 2DEB33A0 F4A13945 D898C296")
        val gy = h("4FE342E2 FE1A7F9B 8EE7EB4A 7C0F9E16 2BCE3357 6B315ECE CBB64068 37BF51F5")
        val n = h("FFFFFFFF 00000000 FFFFFFFF FFFFFFFF BCE6FAAD A7179E84 F3B9CAC2 FC632551")
        return ECParameterSpec(
            java.security.spec.EllipticCurve(java.security.spec.ECFieldFp(p), a, b),
            ECPoint(gx, gy),
            n,
            1,
        )
    }

    fun ecdhSharedSecret(myPrivate: PrivateKey, peerPublic: PublicKey): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(myPrivate)
        ka.doPhase(peerPublic, true)
        return ka.generateSecret()
    }

    fun signEcdsa(privateKey: PrivateKey, data: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey, random)
        sig.update(data)
        return sig.sign()
    }

    fun verifyEcdsa(publicKey: PublicKey, data: ByteArray, signature: ByteArray): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(data)
            sig.verify(signature)
        } catch (_: Throwable) {
            false
        }
    }

    fun pinBoundHmac(message: ByteArray, salt: ByteArray, pinBytes: ByteArray): ByteArray {
        val keyMat = MessageDigest.getInstance("SHA-256").digest(salt + pinBytes)
        return hmacSha256(keyMat, message)
    }

    /** RFC 5869 HKDF-SHA256 producing [length] bytes (16 bytes for AES-128 session key). */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 16): ByteArray {
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        val prk = hmacSha256(actualSalt, ikm)
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            t = hmacSha256(prk, t + info + byteArrayOf(counter.toByte()))
            val copy = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, copy)
            pos += copy
            counter++
        }
        return out
    }

    fun deriveSessionKey(sharedSecret: ByteArray, nonce: ByteArray, alias: String = "session_key"): ByteArray {
        val salt = MessageDigest.getInstance("SHA-256").digest(nonce)
        return hkdfSha256(sharedSecret, salt, alias.toByteArray(Charsets.UTF_8), 16)
    }

    /**
     * Exact ICCOA SecurityManager wire format:
     *   [4B big-endian ivLen][iv (12B)][4B big-endian ctLen][ciphertext + 16B GCM tag]
     */
    fun encryptUCarPayload(sessionKey: ByteArray, plaintext: ByteArray): ByteArray {
        val iv = ByteArray(GCM_IV_LEN).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        val ct = cipher.doFinal(plaintext)
        val buf = java.nio.ByteBuffer.allocate(4 + iv.size + 4 + ct.size).order(java.nio.ByteOrder.BIG_ENDIAN)
        buf.putInt(iv.size)
        buf.put(iv)
        buf.putInt(ct.size)
        buf.put(ct)
        return buf.array()
    }

    fun decryptUCarPayload(sessionKey: ByteArray, encoded: ByteArray): ByteArray {
        require(encoded.size > 8) { "Encrypted UCar payload too short: ${encoded.size}" }
        val buf = java.nio.ByteBuffer.wrap(encoded).order(java.nio.ByteOrder.BIG_ENDIAN)
        val ivLen = buf.int
        require(ivLen in 12..16 && 4 + ivLen + 4 <= encoded.size) { "Invalid ivLen=$ivLen" }
        val iv = ByteArray(ivLen)
        buf.get(iv)
        val ctLen = buf.int
        require(ctLen >= 16 && 4 + ivLen + 4 + ctLen <= encoded.size) { "Invalid ctLen=$ctLen" }
        val ct = ByteArray(ctLen)
        buf.get(ct)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    /** Encrypts with AES-128-GCM; returns (12-byte IV || ciphertext+16-byte tag). */
    fun encryptAesGcm(sessionKey: ByteArray, plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        val iv = ByteArray(GCM_IV_LEN).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sessionKey, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return iv + ct
    }

    /** Decrypts (12-byte IV || ciphertext+16-byte tag) with AES-128-GCM. */
    fun decryptAesGcm(sessionKey: ByteArray, ivAndCiphertext: ByteArray, aad: ByteArray? = null): ByteArray {
        require(ivAndCiphertext.size >= GCM_IV_LEN + 16) { "AES-GCM input too short" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(sessionKey, "AES"),
            GCMParameterSpec(GCM_TAG_BITS, ivAndCiphertext, 0, GCM_IV_LEN),
        )
        if (aad != null && aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ivAndCiphertext, GCM_IV_LEN, ivAndCiphertext.size - GCM_IV_LEN)
    }

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { random.nextBytes(it) }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun toFixedUnsigned32(v: BigInteger): ByteArray {
        val raw = v.toByteArray()
        val out = ByteArray(32)
        if (raw.size == 32) return raw
        if (raw.size > 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }
}
