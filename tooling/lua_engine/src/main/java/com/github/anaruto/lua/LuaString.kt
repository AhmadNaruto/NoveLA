package com.github.anaruto.lua

/**
 * Represents Lua string values, preserving raw bytes losslessly across JNI boundaries.
 */
class LuaString private constructor(
    rawBytes: ByteArray?,
    initialString: String?
) : LuaValue() {

    @Volatile
    private var cachedBytes: ByteArray? = rawBytes

    @Volatile
    private var cachedString: String? = initialString

    private val value: String
        get() {
            var s = cachedString
            if (s == null) {
                s = String(cachedBytes ?: ByteArray(0), Charsets.UTF_8)
                cachedString = s
            }
            return s
        }

    companion object {
        @JvmField
        val s_metatable: LuaTable = LuaTable()

        @JvmStatic
        fun valueOf(s: String): LuaString = LuaString(null, s)

        @JvmStatic
        fun fromBytes(bytes: ByteArray): LuaString = LuaString(bytes.copyOf(), null)

        @JvmStatic
        fun valueOf(bytes: ByteArray): LuaString = fromBytes(bytes)

        @JvmStatic
        @JvmName("fromNativeBytes")
        fun fromNativeBytes(bytes: ByteArray): LuaString = LuaString(bytes, null)
    }

    /** Returns the underlying UTF-8 / raw byte slice for JNI marshaling without extra copying. */
    fun toUtf8Bytes(): ByteArray {
        var b = cachedBytes
        if (b == null) {
            b = value.toByteArray(Charsets.UTF_8)
            cachedBytes = b
        }
        return b
    }

    /** Returns a defensive copy of the raw bytes held by this LuaString. */
    fun toByteArray(): ByteArray = toUtf8Bytes().copyOf()

    override fun type(): Int = TSTRING
    override fun isstring(): Boolean = true

    override fun toint(): Int = value.toIntOrNull() ?: 0
    override fun tolong(): Long = value.toLongOrNull() ?: 0L
    override fun todouble(): Double = value.toDoubleOrNull() ?: 0.0

    override fun tojstring(): String = value
    override fun toString(): String = value

    override fun checkjstring(): String = value

    override fun length(): Int = value.length

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LuaString) return false
        return toUtf8Bytes().contentEquals(other.toUtf8Bytes())
    }

    override fun hashCode(): Int = toUtf8Bytes().contentHashCode()
}
