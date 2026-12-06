package com.github.anaruto.lua

import java.util.Collections
import java.util.LinkedHashMap

/**
 * Represents a Lua table, adapting LuaJ's `LuaTable`.
 *
 * Can function both as a standalone in-memory table and as a bridge to native Lua tables.
 */
open class LuaTable : LuaValue() {

    private val map: MutableMap<LuaValue, LuaValue> = LinkedHashMap()
    private var metatable: LuaValue = NIL

    override fun type(): Int = TTABLE
    override fun istable(): Boolean = true
    override fun checktable(): LuaTable = this

    override fun getmetatable(): LuaValue = metatable

    override fun setmetatable(metatable: LuaValue): LuaValue {
        this.metatable = metatable
        return this
    }

    override operator fun get(key: LuaValue): LuaValue {
        val direct = map[key]
        if (direct != null && !direct.isnil()) {
            return direct
        }
        if (!metatable.isnil()) {
            val indexHandler = metatable.get(INDEX)
            if (indexHandler.istable()) {
                return indexHandler.get(key)
            } else if (indexHandler.isfunction()) {
                return indexHandler.call(this, key)
            }
        }
        return NIL
    }

    override operator fun set(key: LuaValue, value: LuaValue) {
        if (value.isnil()) {
            map.remove(key)
        } else {
            map[key] = value
        }
    }

    override fun rawget(key: LuaValue): LuaValue = map[key] ?: NIL
    override fun rawget(key: String): LuaValue = rawget(valueOf(key))
    override fun rawget(key: Int): LuaValue = rawget(valueOf(key))

    override fun rawset(key: LuaValue, value: LuaValue): LuaTable {
        if (value.isnil()) {
            map.remove(key)
        } else {
            map[key] = value
        }
        return this
    }
    override fun rawset(key: String, value: LuaValue): LuaTable = rawset(valueOf(key), value)
    override fun rawset(key: Int, value: LuaValue): LuaTable = rawset(valueOf(key), value)

    override fun length(): Int {
        var len = 0
        while (get(valueOf(len + 1)) !is LuaNil) {
            len++
        }
        return len
    }

    open fun keys(): List<LuaValue> {
        return ArrayList(map.keys)
    }

    open fun keysArray(): Array<LuaValue> = keys().toTypedArray()

    open fun toMap(): Map<LuaValue, LuaValue> {
        return Collections.unmodifiableMap(map)
    }

    override fun tojstring(): String = toString()

    override fun toString(): String {
        return map.entries.joinToString(prefix = "{", postfix = "}") { (k, v) ->
            "${k.tojstring()}=${v.tojstring()}"
        }
    }
}

/**
 * Native bridge implementation of a Lua table residing inside the C Lua state.
 *
 * Keeps a registry reference in `LUA_REGISTRYINDEX` to ensure the table is not garbage-collected.
 */
@androidx.annotation.Keep
class NativeLuaTable internal constructor(
    @JvmField internal val statePtr: Long,
    @JvmField internal val ref: Int
) : LuaTable(), AutoCloseable {

    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
    private val globals: Globals? = Globals.fromPointer(statePtr)
    private val autoUnrefHandle: Globals.PhantomRefKey? = globals?.registerAutoUnref(this, ref)

    private inline fun <T> withNativeRead(fallback: T, block: (Long) -> T): T {
        val g = globals
        if (g != null) {
            return synchronized(g) {
                g.drainUnrefs()
                if (g.isClosed || ref == -1 || closed.get()) fallback else block(g.statePtr)
            }
        }
        if (statePtr == 0L || ref == -1 || closed.get()) return fallback
        return block(statePtr)
    }

    private inline fun withNativeWrite(block: (Long) -> Unit) {
        val g = globals
        if (g != null) {
            synchronized(g) {
                g.drainUnrefs()
                if (g.isClosed || ref == -1 || closed.get()) throw LuaError("Native table is closed or invalid")
                block(g.statePtr)
            }
            return
        }
        if (statePtr == 0L || ref == -1 || closed.get()) throw LuaError("Native table is closed or invalid")
        block(statePtr)
    }

    override fun getmetatable(): LuaValue = withNativeRead(NIL) { ptr ->
        Globals.nativeTableGetMetatable(ptr, ref)
    }

    override fun setmetatable(metatable: LuaValue): LuaValue {
        withNativeWrite { ptr -> Globals.nativeTableSetMetatable(ptr, ref, metatable) }
        return this
    }

    override operator fun get(key: LuaValue): LuaValue = withNativeRead(NIL) { ptr ->
        Globals.nativeTableGet(ptr, ref, key)
    }

    override operator fun get(key: String): LuaValue = withNativeRead(NIL) { ptr ->
        Globals.nativeTableGetString(ptr, ref, key)
    }

    override operator fun get(key: Int): LuaValue = withNativeRead(NIL) { ptr ->
        Globals.nativeTableGetInt(ptr, ref, key)
    }

    override operator fun set(key: LuaValue, value: LuaValue) {
        withNativeWrite { ptr -> Globals.nativeTableSet(ptr, ref, key, value) }
    }

    override fun rawget(key: LuaValue): LuaValue = get(key)

    override fun rawset(key: LuaValue, value: LuaValue): LuaTable {
        set(key, value)
        return this
    }

    override fun length(): Int = withNativeRead(0) { ptr ->
        Globals.nativeTableLength(ptr, ref)
    }

    internal fun extractStringMatrix(keys: Array<String>, modes: IntArray): Array<String?>? =
        withNativeRead(null) { ptr ->
            Globals.nativeExtractTableRows(ptr, ref, keys, modes)
        }

    override fun keys(): List<LuaValue> = withNativeRead(emptyList()) { ptr ->
        Globals.nativeTableKeys(ptr, ref).toList()
    }

    override fun toMap(): Map<LuaValue, LuaValue> {
        val result = LinkedHashMap<LuaValue, LuaValue>()
        for (k in keys()) {
            result[k] = get(k)
        }
        return result
    }

    override fun toString(): String {
        return "table: 0x" + Integer.toHexString(ref)
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val g = globals
            if (g != null) {
                g.manualUnref(ref, autoUnrefHandle)
            } else if (statePtr != 0L && ref != -1) {
                Globals.nativeUnref(statePtr, ref)
            }
        }
    }
}
