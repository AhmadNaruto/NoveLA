package my.noveldokusha.scraper

import com.github.anaruto.lua.Globals
import com.github.anaruto.lua.LuaError
import com.github.anaruto.lua.LuaString
import com.github.anaruto.lua.LuaValue
import com.github.anaruto.lua.OneArgFunction
import com.github.anaruto.lua.ThreeArgFunction
import com.github.anaruto.lua.TwoArgFunction
import com.github.anaruto.lua.VarArgFunction
import com.github.anaruto.lua.Varargs
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val MAX_INFLATE_BYTES = 32 * 1024 * 1024

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .toHexLower()

internal fun ByteArray.toHexLower(): String =
    joinToString("") { b -> (b.toInt() and 0xFF).toString(16).padStart(2, '0') }

internal fun checkLuaBytes(value: LuaValue, fnName: String, argIndex: Int): ByteArray {
    if (value.type() != LuaValue.TSTRING) {
        throw LuaError("$fnName: bad argument #$argIndex (string expected, got ${value.typename()})")
    }
    return (value as? LuaString)?.toUtf8Bytes() ?: value.checkjstring().toByteArray(Charsets.UTF_8)
}

internal fun checkLuaText(value: LuaValue, fnName: String, argIndex: Int): String {
    if (value.type() != LuaValue.TSTRING) {
        throw LuaError("$fnName: bad argument #$argIndex (string expected, got ${value.typename()})")
    }
    return value.checkjstring()
}

internal fun registerLuaCryptoAndUnpackApis(globals: Globals) {
    globals.set("sha256", Sha256Function() as LuaValue)
    globals.set("md5", Md5Function() as LuaValue)
    globals.set("sha1", Sha1Function() as LuaValue)
    globals.set("crc32", Crc32Function() as LuaValue)
    globals.set("hmac_sha256", HmacSha256Function() as LuaValue)
    globals.set("pbkdf2", Pbkdf2Function() as LuaValue)
    globals.set("aes_gcm_decrypt", AesGcmDecryptFunction() as LuaValue)
    globals.set("aes_decrypt", AesDecryptFunction() as LuaValue)
    globals.set("aes_ctr", AesCtrFunction() as LuaValue)
    globals.set("rc4", Rc4Function() as LuaValue)
    globals.set("rsa_decrypt", RsaDecryptFunction() as LuaValue)
    globals.set("inflate", InflateFunction() as LuaValue)
    globals.set("unpack_packed", UnpackPackedFunction() as LuaValue)
}

private fun digestBytes(algorithm: String, data: ByteArray): ByteArray =
    MessageDigest.getInstance(algorithm).digest(data)

private fun isValidAesKeyLen(len: Int): Boolean = len == 16 || len == 24 || len == 32

internal class Sha256Function : OneArgFunction() {
    override fun call(arg: LuaValue): LuaValue =
        LuaString.fromBytes(digestBytes("SHA-256", checkLuaBytes(arg, "sha256", 1)))
}

internal class Md5Function : OneArgFunction() {
    override fun call(arg: LuaValue): LuaValue =
        LuaString.fromBytes(digestBytes("MD5", checkLuaBytes(arg, "md5", 1)))
}

internal class Sha1Function : TwoArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
        val data = checkLuaBytes(a1, "sha1", 1)
        val mode = if (a2.isnil()) "raw" else checkLuaText(a2, "sha1", 2)
        val digest = digestBytes("SHA-1", data)
        return when (mode) {
            "raw" -> LuaString.fromBytes(digest)
            "hex" -> LuaValue.valueOf(digest.toHexLower())
            else -> throw LuaError("sha1: unknown mode '$mode', expected 'raw' or 'hex'")
        }
    }
}

internal class Crc32Function : OneArgFunction() {
    override fun call(arg: LuaValue): LuaValue {
        val data = checkLuaBytes(arg, "crc32", 1)
        val crc = CRC32().apply { update(data) }.value
        return LuaValue.valueOf(crc)
    }
}

internal class HmacSha256Function : TwoArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
        val key = checkLuaBytes(a1, "hmac_sha256", 1)
        val data = checkLuaBytes(a2, "hmac_sha256", 2)
        // RFC 2104 allows zero-length keys (padded with 0x00), whereas SecretKeySpec rejects ByteArray(0).
        val effectiveKey = if (key.isEmpty()) ByteArray(1) else key
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(effectiveKey, "HmacSHA256"))
        return LuaString.fromBytes(mac.doFinal(data))
    }
}

internal class Pbkdf2Function : VarArgFunction() {
    override fun onInvoke(args: Varargs): Varargs {
        val password = checkLuaText(args.arg(1), "pbkdf2", 1)
        val salt = checkLuaBytes(args.arg(2), "pbkdf2", 2)
        val iterArg = args.arg(3)
        if (!iterArg.isnumber()) {
            throw LuaError("pbkdf2: bad argument #3 (number expected, got ${iterArg.typename()})")
        }
        val iterDouble = iterArg.todouble()
        val iterations = iterArg.toint()
        if (iterations < 1 || iterDouble != iterations.toDouble()) {
            throw LuaError("pbkdf2: iterations must be a positive integer")
        }
        val dkLenArg = args.arg(4)
        if (!dkLenArg.isnumber()) {
            throw LuaError("pbkdf2: bad argument #4 (number expected, got ${dkLenArg.typename()})")
        }
        val dkLenDouble = dkLenArg.todouble()
        val dkLen = dkLenArg.toint()
        if (dkLen < 1 || dkLenDouble != dkLen.toDouble()) {
            throw LuaError("pbkdf2: dkLen must be a positive integer")
        }
        val hashArg = args.arg(5)
        val hash = if (hashArg.isnil()) "sha256" else checkLuaText(hashArg, "pbkdf2", 5).lowercase(Locale.ROOT)
        val algo = when (hash) {
            "sha1" -> "PBKDF2WithHmacSHA1"
            "sha256" -> "PBKDF2WithHmacSHA256"
            "sha512" -> "PBKDF2WithHmacSHA512"
            else -> throw LuaError("pbkdf2: unsupported hash '$hash', expected sha1, sha256, or sha512")
        }
        return try {
            val spec = PBEKeySpec(password.toCharArray(), salt, iterations, dkLen * 8)
            val key = SecretKeyFactory.getInstance(algo).generateSecret(spec).encoded
            LuaString.fromBytes(key)
        } catch (e: Exception) {
            throw LuaError("pbkdf2: derivation failed (${e.message ?: "error"})")
        }
    }
}

internal class AesGcmDecryptFunction : VarArgFunction() {
    override fun onInvoke(args: Varargs): Varargs {
        val key = checkLuaBytes(args.arg(1), "aes_gcm_decrypt", 1)
        val iv = checkLuaBytes(args.arg(2), "aes_gcm_decrypt", 2)
        val ct = checkLuaBytes(args.arg(3), "aes_gcm_decrypt", 3)
        val tag = checkLuaBytes(args.arg(4), "aes_gcm_decrypt", 4)
        if (!isValidAesKeyLen(key.size) || iv.isEmpty() || tag.isEmpty()) {
            return LuaValue.NIL
        }
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(tag.size * 8, iv))
            val input = ByteArray(ct.size + tag.size)
            System.arraycopy(ct, 0, input, 0, ct.size)
            System.arraycopy(tag, 0, input, ct.size, tag.size)
            LuaString.fromBytes(cipher.doFinal(input))
        } catch (_: Exception) {
            LuaValue.NIL
        }
    }
}

internal class AesDecryptFunction : ThreeArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue, a3: LuaValue): LuaValue {
        val dataB64 = checkLuaText(a1, "aes_decrypt", 1)
        val key = checkLuaBytes(a2, "aes_decrypt", 2)
        val iv = checkLuaBytes(a3, "aes_decrypt", 3)
        if (!isValidAesKeyLen(key.size) || iv.size != 16) {
            return LuaValue.NIL
        }
        val raw = decodeBase64Lenient(dataB64) ?: return LuaValue.NIL
        if (raw.isEmpty() || raw.size % 16 != 0) {
            return LuaValue.NIL
        }
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            LuaString.fromBytes(cipher.doFinal(raw))
        } catch (_: Exception) {
            LuaValue.NIL
        }
    }
}

internal class AesCtrFunction : ThreeArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue, a3: LuaValue): LuaValue {
        val data = checkLuaBytes(a1, "aes_ctr", 1)
        val key = checkLuaBytes(a2, "aes_ctr", 2)
        val iv = checkLuaBytes(a3, "aes_ctr", 3)
        if (!isValidAesKeyLen(key.size)) {
            throw LuaError("aes_ctr: invalid key length ${key.size}, expected 16, 24, or 32")
        }
        if (iv.size != 16) {
            throw LuaError("aes_ctr: invalid iv length ${iv.size}, expected 16")
        }
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return LuaString.fromBytes(cipher.doFinal(data))
    }
}

internal class Rc4Function : TwoArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
        val key = checkLuaBytes(a1, "rc4", 1)
        val data = checkLuaBytes(a2, "rc4", 2)
        if (key.isEmpty()) {
            throw LuaError("rc4: key cannot be empty")
        }
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0..255) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
        }
        val out = ByteArray(data.size)
        var i = 0
        j = 0
        for (k in data.indices) {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val tmp = s[i]
            s[i] = s[j]
            s[j] = tmp
            val keystream = s[(s[i] + s[j]) and 0xFF]
            out[k] = ((data[k].toInt() and 0xFF) xor keystream).toByte()
        }
        return LuaString.fromBytes(out)
    }
}

internal class RsaDecryptFunction : TwoArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
        val data = checkLuaBytes(a1, "rsa_decrypt", 1)
        val keyText = checkLuaText(a2, "rsa_decrypt", 2)
        val cleanedKey = keyText
            .lineSequence()
            .filterNot { it.trimStart().startsWith("-----") }
            .joinToString("")
        val derBytes = decodeBase64Lenient(cleanedKey)
            ?: throw LuaError("rsa_decrypt: invalid Base64 private key")
        return try {
            val privateKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(derBytes))
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.DECRYPT_MODE, privateKey)
            LuaString.fromBytes(cipher.doFinal(data))
        } catch (e: Exception) {
            throw LuaError("rsa_decrypt: decryption failed (${e.message ?: "error"})")
        }
    }
}

internal class InflateFunction : TwoArgFunction() {
    override fun call(a1: LuaValue, a2: LuaValue): LuaValue {
        val data = checkLuaBytes(a1, "inflate", 1)
        val mode = if (a2.isnil()) "zlib" else checkLuaText(a2, "inflate", 2)
        if (mode != "zlib" && mode != "gzip") {
            return LuaValue.NIL
        }
        if (data.isEmpty()) {
            return LuaValue.NIL
        }
        return try {
            val stream = if (mode == "gzip") {
                GZIPInputStream(ByteArrayInputStream(data))
            } else {
                InflaterInputStream(ByteArrayInputStream(data))
            }
            val out = stream.use { input ->
                val baos = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_INFLATE_BYTES) {
                        return LuaValue.NIL
                    }
                    baos.write(buf, 0, n)
                }
                baos.toByteArray()
            }
            LuaString.fromBytes(out)
        } catch (_: Exception) {
            LuaValue.NIL
        }
    }
}

internal class UnpackPackedFunction : OneArgFunction() {
    override fun call(arg: LuaValue): LuaValue {
        val script = checkLuaText(arg, "unpack_packed", 1)
        return LuaValue.valueOf(unpackDeanEdwardsPacker(script))
    }
}

internal fun decodeBase64Lenient(input: String): ByteArray? {
    val out = ByteArrayOutputStream((input.length * 3) / 4 + 3)
    var buf = 0
    var sextetCount = 0
    var padCount = 0

    for (ch in input) {
        if (ch.isWhitespace()) continue
        if (ch == '=') {
            padCount++
            continue
        }
        if (padCount > 0) return null
        val v = when (ch) {
            in 'A'..'Z' -> ch.code - 'A'.code
            in 'a'..'z' -> ch.code - 'a'.code + 26
            in '0'..'9' -> ch.code - '0'.code + 52
            '+', '-' -> 62
            '/', '_' -> 63
            else -> return null
        }
        buf = (buf shl 6) or v
        sextetCount++
        if (sextetCount == 4) {
            out.write((buf ushr 16) and 0xFF)
            out.write((buf ushr 8) and 0xFF)
            out.write(buf and 0xFF)
            buf = 0
            sextetCount = 0
        }
    }

    if (padCount > 2) return null
    if (sextetCount == 1) return null
    if (sextetCount == 0) {
        return if (padCount > 0) null else out.toByteArray()
    }
    if (sextetCount == 2) {
        if (padCount != 0 && padCount != 2) return null
        out.write((buf ushr 4) and 0xFF)
    } else if (sextetCount == 3) {
        if (padCount != 0 && padCount != 1) return null
        out.write((buf ushr 10) and 0xFF)
        out.write((buf ushr 2) and 0xFF)
    }
    return out.toByteArray()
}

private val PACKER_HEADER_REGEX = Regex(
    """eval\(\s*function\s*\(\s*p\s*,\s*a\s*,\s*c\s*,\s*k\s*,\s*e\s*,\s*[rd]\s*\).*?\}\s*\(\s*(?=['"])""",
    RegexOption.DOT_MATCHES_ALL
)
private val PACKER_ARGS_TAIL_REGEX = Regex("""^\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])""")
private val WORD_TOKEN_REGEX = Regex("""\b([0-9a-zA-Z]+)\b""")
private const val PACKER_BASE62_ALPHABET =
    "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

internal fun unpackDeanEdwardsPacker(script: String): String {
    val headerMatch = PACKER_HEADER_REGEX.find(script) ?: return ""
    var pos = headerMatch.range.last + 1
    val (payload, afterPayload) = parseJsQuotedString(script, pos) ?: return ""
    pos = afterPayload

    val tailMatch = PACKER_ARGS_TAIL_REGEX.find(script.substring(pos)) ?: return ""
    val radix = tailMatch.groupValues[1].toIntOrNull() ?: return ""
    if (radix !in 2..62) return ""
    pos += tailMatch.range.last
    val (symbolsStr, _) = parseJsQuotedString(script, pos) ?: return ""
    val symtab = symbolsStr.split('|')

    return WORD_TOKEN_REGEX.replace(payload) { match ->
        val token = match.groupValues[1]
        val idx = decodePackerBase(token, radix)
        if (idx in symtab.indices && symtab[idx].isNotEmpty()) symtab[idx] else token
    }
}

private fun parseJsQuotedString(text: String, start: Int): Pair<String, Int>? {
    if (start >= text.length) return null
    val quote = text[start]
    if (quote != '\'' && quote != '"') return null
    val sb = StringBuilder()
    var i = start + 1
    while (i < text.length) {
        val c = text[i]
        if (c == quote) {
            return sb.toString() to (i + 1)
        }
        if (c == '\\' && i + 1 < text.length) {
            val next = text[i + 1]
            when (next) {
                '\\', '\'', '"' -> sb.append(next)
                'n' -> sb.append('\n')
                'r' -> sb.append('\r')
                't' -> sb.append('\t')
                else -> sb.append('\\').append(next)
            }
            i += 2
        } else {
            sb.append(c)
            i++
        }
    }
    return null
}

private fun decodePackerBase(token: String, radix: Int): Int {
    var value = 0
    for (ch in token) {
        val digit = PACKER_BASE62_ALPHABET.indexOf(ch)
        if (digit < 0 || digit >= radix) return -1
        value = value * radix + digit
    }
    return value
}
