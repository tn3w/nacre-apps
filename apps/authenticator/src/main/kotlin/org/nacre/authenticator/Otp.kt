package org.nacre.authenticator

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

val ALGORITHMS = listOf("SHA1", "SHA256", "SHA512")

data class Token(
    val issuer: String,
    val name: String,
    val secret: ByteArray,
    val counterBased: Boolean = false,
    val algorithm: String = "SHA1",
    val digits: Int = 6,
    val period: Int = 30,
    val counter: Long = 0
) {
    val label get() = listOf(issuer, name).filter { it.isNotBlank() }.joinToString(": ")

    fun code(seconds: Long = System.currentTimeMillis() / 1000) =
        hotp(secret, if (counterBased) counter else seconds / period, algorithm, digits)

    fun uri(): String {
        val parameters = buildMap {
            put("secret", base32Encode(secret))
            if (issuer.isNotBlank()) put("issuer", issuer)
            put("algorithm", algorithm)
            put("digits", "$digits")
            if (counterBased) put("counter", "$counter") else put("period", "$period")
        }
        val query = parameters.map { "${it.key}=${encode(it.value)}" }.joinToString("&")
        val label = listOf(issuer, name).filter { it.isNotBlank() }
            .joinToString(":", transform = ::encode)
        return "otpauth://${if (counterBased) "hotp" else "totp"}/$label?$query"
    }

    override fun equals(other: Any?) = other is Token && uri() == other.uri()

    override fun hashCode() = uri().hashCode()
}

fun hotp(secret: ByteArray, counter: Long, algorithm: String, digits: Int): String {
    val mac = Mac.getInstance("Hmac$algorithm")
    mac.init(SecretKeySpec(secret, "RAW"))
    val hash = mac.doFinal(ByteBuffer.allocate(8).putLong(counter).array())
    val offset = hash.last().toInt() and 0xF
    val binary = ByteBuffer.wrap(hash, offset, 4).int and 0x7FFFFFFF
    var modulus = 1
    repeat(digits) { modulus *= 10 }
    return (binary % modulus).toString().padStart(digits, '0')
}

fun parseUri(text: String): Token? {
    val uri = runCatching { URI(text.trim()) }.getOrNull() ?: return null
    if (uri.scheme != "otpauth" || uri.host !in listOf("totp", "hotp")) return null

    val parameters = uri.rawQuery.orEmpty().split("&").associate {
        decode(it.substringBefore("=")).lowercase() to decode(it.substringAfter("=", ""))
    }
    val secret = base32Decode(parameters["secret"].orEmpty()) ?: return null
    val label = decode(uri.rawPath.orEmpty().removePrefix("/"))
    val issuer = parameters["issuer"] ?: label.substringBefore(":", "").trim()
    val algorithm = parameters["algorithm"]?.uppercase() ?: "SHA1"
    val digits = parameters["digits"]?.toIntOrNull() ?: 6
    val period = parameters["period"]?.toIntOrNull() ?: 30

    return Token(
        issuer = issuer,
        name = label.substringAfter(":").trim(),
        secret = secret,
        counterBased = uri.host == "hotp",
        algorithm = algorithm,
        digits = digits,
        period = period,
        counter = parameters["counter"]?.toLongOrNull() ?: 0
    ).takeIf(::isValid)
}

fun isValid(token: Token) = token.secret.isNotEmpty() && token.algorithm in ALGORITHMS &&
    token.digits in 6..8 && token.period > 0 && token.counter >= 0

fun base32Decode(text: String): ByteArray? {
    val clean = text.uppercase().filterNot { it in " -=" }
    if (clean.isEmpty() || clean.any { it !in BASE32 }) return null
    val bits = clean.map { BASE32.indexOf(it).toString(2).padStart(5, '0') }
        .joinToString("")
    return bits.chunked(8).filter { it.length == 8 }
        .map { it.toInt(2).toByte() }
        .toByteArray()
}

fun base32Encode(bytes: ByteArray): String {
    val bits = bytes.joinToString("") { it.toUByte().toString(2).padStart(8, '0') }
    return bits.chunked(5).map { BASE32[it.padEnd(5, '0').toInt(2)] }.joinToString("")
}

private fun encode(text: String) =
    URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")

private fun decode(text: String) = URLDecoder.decode(text, Charsets.UTF_8)
