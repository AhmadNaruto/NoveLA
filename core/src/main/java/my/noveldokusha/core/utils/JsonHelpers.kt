package my.noveldokusha.core.utils

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

val AppJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

fun Any?.toJsonElement(): JsonElement = when (this) {
    null -> JsonNull
    is JsonElement -> this
    is Boolean -> JsonPrimitive(this)
    is Int -> JsonPrimitive(this)
    is Long -> JsonPrimitive(this)
    is Short -> JsonPrimitive(this.toInt())
    is Byte -> JsonPrimitive(this.toInt())
    is Float -> if (isFinite()) JsonPrimitive(this) else JsonNull
    is Double -> if (isFinite()) JsonPrimitive(this) else JsonNull
    is Number -> toDouble().let { if (it.isFinite()) JsonPrimitive(it) else JsonNull }
    is String -> JsonPrimitive(this)
    is Map<*, *> -> JsonObject(
        entries.associate { (k, v) -> k.toString() to v.toJsonElement() }
    )
    is Iterable<*> -> JsonArray(map { it.toJsonElement() })
    is Array<*> -> JsonArray(map { it.toJsonElement() })
    else -> JsonPrimitive(toString())
}

fun JsonElement.toAny(): Any? = when (this) {
    JsonNull -> null
    is JsonPrimitive -> {
        if (isString) {
            content
        } else {
            booleanOrNull
                ?: longOrNull?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it }
                ?: doubleOrNull
                ?: content
        }
    }
    is JsonArray -> map { it.toAny() }
    is JsonObject -> entries.associate { (k, v) -> k to v.toAny() }
}

fun Map<String, Any?>.toJsonString(): String = toJsonElement().toString()

fun parseJsonObjectMap(raw: String): Map<String, Any>? {
    val obj = AppJson.parseToJsonElement(raw) as? JsonObject ?: return null
    val result = LinkedHashMap<String, Any>(obj.size)
    for ((k, v) in obj) {
        v.toAny()?.let { result[k] = it }
    }
    return result
}
