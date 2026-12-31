package me.rerere.rikkahub.listen

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Protocol constants are public, not account credentials. Use JCA for the wire format.
internal object CloudWire {
    private val random = SecureRandom()
    private val modulus = BigInteger(
        "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7",
        16
    )

    fun device() = ByteArray(26).also(random::nextBytes).hex().uppercase()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun web(input: JsonObject): Map<String, String> {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val key = buildString { repeat(16) { append(chars[random.nextInt(chars.length)]) } }
        fun encode(text: String, secret: String): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret.toByteArray(), "AES"),
                IvParameterSpec("0102030405060708".toByteArray()))
            return Base64.getEncoder().encodeToString(cipher.doFinal(text.toByteArray()))
        }
        val encrypted = BigInteger(1, key.reversed().toByteArray())
            .modPow(BigInteger.valueOf(65537), modulus).toString(16).padStart(256, '0')
        return mapOf("params" to encode(encode(input.toString(), "0CoJUm6Qyw8W8jud"), key), "encSecKey" to encrypted)
    }

    fun mobile(path: String, input: JsonObject): Map<String, String> {
        val body = JsonObject(input + ("header" to JsonPrimitive("{}"))).toString()
        val digest = MessageDigest.getInstance("MD5")
            .digest("nobody${path}use${body}md5forencrypt".toByteArray()).hex()
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("e82ckenh8dichen8".toByteArray(), "AES"))
        val payload = listOf(path, body, digest).joinToString("-36cd479b6b5-")
        return mapOf("params" to cipher.doFinal(payload.toByteArray()).hex().uppercase())
    }
}
