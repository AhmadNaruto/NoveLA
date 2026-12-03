package my.noveldokusha.scraper

import com.github.anaruto.lua.LuaError
import com.github.anaruto.lua.LuaString
import com.github.anaruto.lua.LuaValue
import com.github.anaruto.lua.Varargs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.util.Base64
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class LuaV2CryptoAndLibTest {

    @Test
    fun `isValidLibraryId allows lowercase alphanumeric and underscore only`() {
        assertTrue(isValidLibraryId("utils_v2"))
        assertTrue(isValidLibraryId("aes128"))
        assertFalse(isValidLibraryId(""))
        assertFalse(isValidLibraryId("MyLib"))
        assertFalse(isValidLibraryId("../evil"))
        assertFalse(isValidLibraryId("a-b"))
        assertFalse(isValidLibraryId("a/b"))
    }

    @Test
    fun `sha256 md5 sha1 crc32 hmac_sha256 match RFC and binary vectors`() {
        val rawSha256 = (Sha256Function().call(LuaValue.valueOf("abc")) as LuaString).toUtf8Bytes()
        assertEquals(32, rawSha256.size)
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            rawSha256.toHexLower()
        )

        val rawMd5 = (Md5Function().call(LuaValue.valueOf("abc")) as LuaString).toUtf8Bytes()
        assertEquals(16, rawMd5.size)
        assertEquals("900150983cd24fb0d6963f7d28e17f72", rawMd5.toHexLower())

        val sha1Hex = Sha1Function().call(LuaValue.valueOf("abc"), LuaValue.valueOf("hex")).tojstring()
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", sha1Hex)

        assertEquals(3421780262L, Crc32Function().call(LuaValue.valueOf("123456789")).tolong())
        assertEquals(0L, Crc32Function().call(LuaValue.valueOf("")).tolong())

        // RFC 4231 test case 2 + zero-length key safety
        val hmac = (HmacSha256Function().call(
            LuaValue.valueOf("Jefe"),
            LuaValue.valueOf("what do ya want for nothing?")
        ) as LuaString).toUtf8Bytes()
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hmac.toHexLower()
        )
        assertEquals(32, (HmacSha256Function().call(LuaValue.valueOf(""), LuaValue.valueOf("x")) as LuaString).toUtf8Bytes().size)
    }

    @Test
    fun `crypto helpers reject non-string Lua arguments strictly`() {
        assertThrows(LuaError::class.java) {
            Sha256Function().call(LuaValue.valueOf(123))
        }
        assertThrows(LuaError::class.java) {
            Crc32Function().call(LuaValue.valueOf(42))
        }
        assertThrows(LuaError::class.java) {
            Sha1Function().call(LuaValue.valueOf("abc"), LuaValue.valueOf("unknown"))
        }
    }

    @Test
    fun `pbkdf2 supports sha1 sha256 sha512 and rejects invalid params`() {
        val dk = (Pbkdf2Function().invoke(
            Varargs.of(
                LuaValue.valueOf("password"),
                LuaValue.valueOf("salt"),
                LuaValue.valueOf(2),
                LuaValue.valueOf(32),
                LuaValue.valueOf("sha256")
            )
        ).arg1() as LuaString).toUtf8Bytes()
        assertEquals("ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43", dk.toHexLower())

        assertThrows(LuaError::class.java) {
            Pbkdf2Function().invoke(
                Varargs.of(
                    LuaValue.valueOf("password"),
                    LuaValue.valueOf("salt"),
                    LuaValue.valueOf(0),
                    LuaValue.valueOf(16)
                )
            )
        }
    }

    @Test
    fun `aes_gcm aes_cbc aes_ctr rc4 rsa_decrypt roundtrip cleanly`() {
        val key16 = ByteArray(16) { it.toByte() }
        val iv16 = ByteArray(16) { (0x10 + it).toByte() }
        val plain = "Hello v2 binary \u0000 payload!".toByteArray(Charsets.UTF_8)

        // AES-GCM
        val gcmIv = ByteArray(12) { it.toByte() }
        val gcmEnc = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), GCMParameterSpec(128, gcmIv))
        }.doFinal(plain)
        val ct = gcmEnc.copyOfRange(0, gcmEnc.size - 16)
        val tag = gcmEnc.copyOfRange(gcmEnc.size - 16, gcmEnc.size)
        val gcmOut = (AesGcmDecryptFunction().invoke(
            Varargs.of(LuaString.fromBytes(key16), LuaString.fromBytes(gcmIv), LuaString.fromBytes(ct), LuaString.fromBytes(tag))
        ).arg1() as LuaString).toUtf8Bytes()
        assertArrayEquals(plain, gcmOut)
        assertTrue(
            AesGcmDecryptFunction().invoke(
                Varargs.of(LuaString.fromBytes(key16), LuaString.fromBytes(gcmIv), LuaString.fromBytes(ct), LuaString.fromBytes(ByteArray(16)))
            ).arg1().isnil()
        )

        // AES-256-CBC (base64)
        val key32 = ByteArray(32) { (it * 3).toByte() }
        val cbcEnc = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), IvParameterSpec(iv16))
        }.doFinal(plain)
        val cbcOut = (AesDecryptFunction().call(
            LuaValue.valueOf(Base64.getEncoder().encodeToString(cbcEnc)),
            LuaString.fromBytes(key32),
            LuaString.fromBytes(iv16)
        ) as LuaString).toUtf8Bytes()
        assertArrayEquals(plain, cbcOut)
        assertTrue(AesDecryptFunction().call(LuaValue.valueOf("!!!"), LuaString.fromBytes(key32), LuaString.fromBytes(iv16)).isnil())

        // AES-CTR symmetric
        val ctrCipher = AesCtrFunction().call(LuaString.fromBytes(plain), LuaString.fromBytes(key16), LuaString.fromBytes(iv16))
        val ctrPlain = (AesCtrFunction().call(ctrCipher, LuaString.fromBytes(key16), LuaString.fromBytes(iv16)) as LuaString).toUtf8Bytes()
        assertArrayEquals(plain, ctrPlain)
        assertThrows(LuaError::class.java) {
            AesCtrFunction().call(LuaString.fromBytes(plain), LuaString.fromBytes(key16), LuaString.fromBytes(ByteArray(8)))
        }

        // RC4 symmetric
        val rc4Enc = Rc4Function().call(LuaValue.valueOf("secret"), LuaString.fromBytes(plain))
        val rc4Dec = (Rc4Function().call(LuaValue.valueOf("secret"), rc4Enc) as LuaString).toUtf8Bytes()
        assertArrayEquals(plain, rc4Dec)

        // RSA PKCS8
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rsaEnc = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply {
            init(Cipher.ENCRYPT_MODE, kp.public)
        }.doFinal(plain)
        val pkBase64 = Base64.getEncoder().encodeToString(kp.private.encoded)
        val rsaDec = (RsaDecryptFunction().call(LuaString.fromBytes(rsaEnc), LuaValue.valueOf(pkBase64)) as LuaString).toUtf8Bytes()
        assertArrayEquals(plain, rsaDec)
    }

    @Test
    fun `inflate supports zlib gzip and returns nil on corrupt input`() {
        val sample = "Repeated novel chapter text! ".repeat(20).toByteArray(Charsets.UTF_8)

        val deflater = Deflater()
        deflater.setInput(sample)
        deflater.finish()
        val zOut = ByteArrayOutputStream()
        val buf = ByteArray(256)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            zOut.write(buf, 0, n)
        }
        deflater.end()

        val inflatedZ = (InflateFunction().call(LuaString.fromBytes(zOut.toByteArray()), LuaValue.NIL) as LuaString).toUtf8Bytes()
        assertArrayEquals(sample, inflatedZ)

        val gzOut = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(sample) }
        }.toByteArray()
        val inflatedGz = (InflateFunction().call(LuaString.fromBytes(gzOut), LuaValue.valueOf("gzip")) as LuaString).toUtf8Bytes()
        assertArrayEquals(sample, inflatedGz)

        assertTrue(InflateFunction().call(LuaValue.valueOf(""), LuaValue.valueOf("zlib")).isnil())
        assertTrue(InflateFunction().call(LuaString.fromBytes(byteArrayOf(1, 2, 3)), LuaValue.valueOf("zlib")).isnil())
        assertTrue(InflateFunction().call(LuaString.fromBytes(zOut.toByteArray()), LuaValue.valueOf("brotli")).isnil())
    }

    @Test
    fun `decodeBase64Lenient and unpack_packed handle edge cases`() {
        assertArrayEquals("Hello".toByteArray(), decodeBase64Lenient("SGVs\nbG8"))
        assertNull(decodeBase64Lenient("SGVsbG8!"))
        assertNull(decodeBase64Lenient("A=B="))

        val packed = "eval(function(p,a,c,k,e,d){while(c--){if(k[c]){p=p.replace(new RegExp('\\\\b'+c.toString(a)+'\\\\b','g'),k[c])}}return p}('0 1=\\'2\\';',3,3,'var|x|ok'.split('|'),0,{}))"
        assertEquals("var x='ok';", UnpackPackedFunction().call(LuaValue.valueOf(packed)).tojstring())
        assertEquals("", UnpackPackedFunction().call(LuaValue.valueOf("console.log(1)")).tojstring())
    }
}
