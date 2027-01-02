package com.almushrea.selfdev.json

/**
 * Minimal, dependency-free JSON model, parser and writer.
 *
 * Why not kotlinx.serialization / org.json? The dynamic-feature engine must run identically
 * on Android (as a plain JVM library consumed by the app) and on any desktop JVM for tests,
 * with zero external dependencies so it can be vendored into the AndCode APK without adding
 * supply-chain surface. This parser is strict about structure (the feature validator relies
 * on that) and rejects trailing garbage, duplicate-free object building is last-win.
 */
sealed interface JsonValue

data class JsonObject(val entries: Map<String, JsonValue>) : JsonValue

data class JsonArray(val items: List<JsonValue>) : JsonValue

data class JsonString(val value: String) : JsonValue

data class JsonNumber(val raw: String) : JsonValue {
    fun toDoubleOrNull(): Double? = raw.toDoubleOrNull()

    fun toLongOrNull(): Long? = raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
}

data class JsonBool(val value: Boolean) : JsonValue

object JsonNull : JsonValue

class JsonParseException(message: String, val position: Int) : Exception("$message (at index $position)")

object MiniJson {
    fun parse(text: String): JsonValue {
        val p = Parser(text)
        val v = p.parseValue()
        p.skipWs()
        if (!p.atEnd()) throw JsonParseException("Trailing content after JSON value", p.pos)
        return v
    }

    fun stringify(
        value: JsonValue,
        pretty: Boolean = false,
        indent: String = "  ",
    ): String {
        val sb = StringBuilder()
        write(sb, value, pretty, indent, 0, canonical = false)
        return sb.toString()
    }

    /** Canonical form: object keys sorted recursively, no whitespace. Used for checksums. */
    fun canonical(value: JsonValue): String {
        val sb = StringBuilder()
        write(sb, value, pretty = false, indent = "", depth = 0, canonical = true)
        return sb.toString()
    }

    private fun write(
        sb: StringBuilder,
        v: JsonValue,
        pretty: Boolean,
        indent: String,
        depth: Int,
        canonical: Boolean,
    ) {
        when (v) {
            is JsonNull -> sb.append("null")
            is JsonBool -> sb.append(if (v.value) "true" else "false")
            is JsonNumber -> sb.append(v.raw)
            is JsonString -> writeString(sb, v.value)
            is JsonArray -> {
                if (v.items.isEmpty()) {
                    sb.append("[]")
                    return
                }
                sb.append("[")
                v.items.forEachIndexed { i, item ->
                    if (i > 0) sb.append(",")
                    if (pretty) {
                        sb.append("\n")
                        repeat(depth + 1) {
                            sb.append(indent)
                        }
                    }
                    write(sb, item, pretty, indent, depth + 1, canonical)
                }
                if (pretty) {
                    sb.append("\n")
                    repeat(depth) {
                        sb.append(indent)
                    }
                }
                sb.append("]")
            }
            is JsonObject -> {
                if (v.entries.isEmpty()) {
                    sb.append("{}")
                    return
                }
                val keys = if (canonical) v.entries.keys.sorted() else v.entries.keys.toList()
                sb.append("{")
                keys.forEachIndexed { i, k ->
                    if (i > 0) sb.append(",")
                    if (pretty) {
                        sb.append("\n")
                        repeat(depth + 1) {
                            sb.append(indent)
                        }
                    }
                    writeString(sb, k)
                    sb.append(if (pretty) ": " else ":")
                    write(sb, v.entries.getValue(k), pretty, indent, depth + 1, canonical)
                }
                if (pretty) {
                    sb.append("\n")
                    repeat(depth) {
                        sb.append(indent)
                    }
                }
                sb.append("}")
            }
        }
    }

    private fun writeString(
        sb: StringBuilder,
        s: String,
    ) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '' -> sb.append("\\f")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    private class Parser(private val text: String) {
        var pos = 0
            private set

        fun atEnd(): Boolean = pos >= text.length

        fun skipWs() {
            while (pos < text.length && (text[pos] == ' ' || text[pos] == '\n' || text[pos] == '\r' || text[pos] == '\t')) pos++
        }

        fun parseValue(): JsonValue {
            skipWs()
            if (atEnd()) throw JsonParseException("Unexpected end of input", pos)
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonString(parseString())
                't' -> {
                    expectWord("true")
                    JsonBool(true)
                }
                'f' -> {
                    expectWord("false")
                    JsonBool(false)
                }
                'n' -> {
                    expectWord("null")
                    JsonNull
                }
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonParseException("Unexpected character '$c'", pos)
            }
        }

        private fun expectWord(word: String) {
            if (!text.startsWith(word, pos)) throw JsonParseException("Expected '$word'", pos)
            pos += word.length
        }

        private fun parseObject(): JsonObject {
            pos++ // {
            val map = LinkedHashMap<String, JsonValue>()
            skipWs()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return JsonObject(map)
            }
            while (true) {
                skipWs()
                if (atEnd() || text[pos] != '"') throw JsonParseException("Expected object key string", pos)
                val key = parseString()
                skipWs()
                if (atEnd() || text[pos] != ':') throw JsonParseException("Expected ':' after object key", pos)
                pos++
                map[key] = parseValue()
                skipWs()
                if (atEnd()) throw JsonParseException("Unterminated object", pos)
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonObject(map)
                    }
                    else -> throw JsonParseException("Expected ',' or '}' in object", pos)
                }
            }
        }

        private fun parseArray(): JsonArray {
            pos++ // [
            val list = mutableListOf<JsonValue>()
            skipWs()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return JsonArray(list)
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (atEnd()) throw JsonParseException("Unterminated array", pos)
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonArray(list)
                    }
                    else -> throw JsonParseException("Expected ',' or ']' in array", pos)
                }
            }
        }

        private fun parseString(): String {
            // assumes text[pos] == '"'
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) throw JsonParseException("Unterminated escape", pos)
                        when (val e = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) throw JsonParseException("Bad \\u escape", pos)
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw JsonParseException("Bad \\u escape '$hex'", pos)
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw JsonParseException("Unknown escape '\\$e'", pos - 1)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw JsonParseException("Unterminated string", pos)
        }

        private fun parseNumber(): JsonNumber {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            if (pos < text.length && text[pos] == '.') {
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            if (raw.isEmpty() || raw == "-") throw JsonParseException("Bad number", start)
            return JsonNumber(raw)
        }
    }
}

// ---- Convenience accessors used across the engine ----

fun JsonValue?.asObjectOrNull(): Map<String, JsonValue>? = (this as? JsonObject)?.entries

fun JsonValue?.asArrayOrNull(): List<JsonValue>? = (this as? JsonArray)?.items

fun JsonValue?.asStringOrNull(): String? = (this as? JsonString)?.value

fun Map<String, JsonValue>.str(key: String): String? = entriesStr(this, key)

private fun entriesStr(
    m: Map<String, JsonValue>,
    key: String,
): String? = (m[key] as? JsonString)?.value

fun Map<String, JsonValue>.obj(key: String): Map<String, JsonValue>? = (this[key] as? JsonObject)?.entries

fun Map<String, JsonValue>.arr(key: String): List<JsonValue>? = (this[key] as? JsonArray)?.items

fun Map<String, JsonValue>.bool(
    key: String,
    default: Boolean = false,
): Boolean = (this[key] as? JsonBool)?.value ?: default

fun JsonValue.toPlainString(): String =
    when (this) {
        is JsonString -> value
        is JsonNumber -> raw
        is JsonBool -> value.toString()
        is JsonNull -> ""
        else -> MiniJson.canonical(this)
    }
