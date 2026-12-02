package org.nacre.authenticator

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

class WrongPasswordException : Exception("Wrong password")

private const val MAX_SLOTS = 4
private const val MAX_SCRYPT_BLOCKS = 1 shl 20

object Aegis {
    fun isEncrypted(json: String) =
        JSONObject(json).getJSONObject("header").optJSONArray("slots") != null

    fun parse(json: String, password: String = ""): List<Token> {
        val vault = JSONObject(json)
        val header = vault.getJSONObject("header")
        val slots = header.optJSONArray("slots")
        if (slots == null) return entries(vault.getJSONObject("db"))

        val master = unlock(slots, password)
        val params = header.getJSONObject("params")
        val body = Base64.getDecoder().decode(vault.getString("db"))
        val plain = decrypt(master, params, body)
        return entries(JSONObject(plain.decodeToString()))
    }

    private fun unlock(slots: JSONArray, password: String): ByteArray {
        val passwordSlots = List(slots.length()) { slots.getJSONObject(it) }
            .filter { it.getInt("type") == 1 }
            .take(MAX_SLOTS)

        for (slot in passwordSlots) {
            val cost = slot.getInt("n")
            val blockSize = slot.getInt("r")
            val parallelism = slot.getInt("p")
            checkScrypt(cost, blockSize, parallelism)
            val salt = slot.getString("salt").hexToByteArray()
            val key = scrypt(password.toByteArray(), salt, cost, blockSize, parallelism, 32)
            val sealed = slot.getString("key").hexToByteArray()
            try {
                return decrypt(key, slot.getJSONObject("key_params"), sealed)
            } catch (_: AEADBadTagException) {
                continue
            }
        }
        throw WrongPasswordException()
    }

    private fun checkScrypt(cost: Int, blockSize: Int, parallelism: Int) {
        val powerOfTwo = cost > 1 && cost and (cost - 1) == 0
        require(powerOfTwo && blockSize in 1..16 && parallelism in 1..4)
        require(cost.toLong() * blockSize <= MAX_SCRYPT_BLOCKS)
    }

    private fun decrypt(key: ByteArray, params: JSONObject, body: ByteArray): ByteArray {
        val nonce = params.getString("nonce").hexToByteArray()
        val tag = params.getString("tag").hexToByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, nonce)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), spec)
        return cipher.doFinal(body + tag)
    }

    private fun entries(database: JSONObject): List<Token> {
        val entries = database.getJSONArray("entries")
        return List(entries.length()) { entries.getJSONObject(it) }.mapNotNull(::token)
    }

    private fun token(entry: JSONObject): Token? {
        val type = entry.getString("type")
        if (type != "totp" && type != "hotp") return null

        val info = entry.getJSONObject("info")
        val secret = base32Decode(info.getString("secret")) ?: return null
        return Token(
            issuer = entry.optString("issuer"),
            name = entry.optString("name"),
            secret = secret,
            counterBased = type == "hotp",
            algorithm = info.optString("algo", "SHA1").uppercase(),
            digits = info.optInt("digits", 6),
            period = info.optInt("period", 30),
            counter = info.optLong("counter", 0)
        ).takeIf(::isValid)
    }
}

fun scrypt(
    password: ByteArray,
    salt: ByteArray,
    cost: Int,
    blockSize: Int,
    parallelism: Int,
    length: Int
): ByteArray {
    val blockBytes = 128 * blockSize
    val buffer = pbkdf2(password, salt, parallelism * blockBytes)
    val words = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()

    repeat(parallelism) { index ->
        val block = IntArray(blockBytes / 4)
        words.position(index * block.size)
        words.get(block)
        val mixed = romix(block, cost, blockSize)
        words.position(index * block.size)
        words.put(mixed)
    }
    return pbkdf2(password, buffer, length)
}

private fun pbkdf2(password: ByteArray, salt: ByteArray, length: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(password, "RAW")) }
    val blocks = (length + 31) / 32
    val output = (1..blocks).fold(ByteArray(0)) { result, index ->
        result + mac.doFinal(salt + ByteBuffer.allocate(4).putInt(index).array())
    }
    return output.copyOf(length)
}

private fun romix(input: IntArray, cost: Int, blockSize: Int): IntArray {
    val table = arrayOfNulls<IntArray>(cost)
    var block = input
    repeat(cost) {
        table[it] = block
        block = blockMix(block, blockSize)
    }

    repeat(cost) {
        val row = table[block[(2 * blockSize - 1) * 16] and (cost - 1)]!!
        val mixed = IntArray(block.size) { index -> block[index] xor row[index] }
        block = blockMix(mixed, blockSize)
    }
    return block
}

private fun blockMix(input: IntArray, blockSize: Int): IntArray {
    val output = IntArray(input.size)
    var block = input.copyOfRange(input.size - 16, input.size)
    repeat(2 * blockSize) { index ->
        block = salsa(IntArray(16) { block[it] xor input[index * 16 + it] })
        block.copyInto(output, (index / 2 + index % 2 * blockSize) * 16)
    }
    return output
}

private fun salsa(input: IntArray): IntArray {
    val state = input.copyOf()

    fun quarter(a: Int, b: Int, c: Int, d: Int) {
        state[b] = state[b] xor (state[a] + state[d]).rotateLeft(7)
        state[c] = state[c] xor (state[b] + state[a]).rotateLeft(9)
        state[d] = state[d] xor (state[c] + state[b]).rotateLeft(13)
        state[a] = state[a] xor (state[d] + state[c]).rotateLeft(18)
    }

    repeat(4) {
        quarter(0, 4, 8, 12)
        quarter(5, 9, 13, 1)
        quarter(10, 14, 2, 6)
        quarter(15, 3, 7, 11)
        quarter(0, 1, 2, 3)
        quarter(5, 6, 7, 4)
        quarter(10, 11, 8, 9)
        quarter(15, 12, 13, 14)
    }
    return IntArray(16) { state[it] + input[it] }
}
