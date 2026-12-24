package com.phanoos.hoshyardashcam.net

/**
 * A small, forgiving JSON reader for camera answers. Numbers and true/false are returned as text,
 * because cameras write the same value as 1 in one firmware and as "1" in the next.
 * Results: Map<String, Any?>, List<Any?>, String or null.
 */
internal object Json {
    /** The object in [text], or null if there is none (also when the text is cut off or not JSON at all). */
    @Suppress("UNCHECKED_CAST")
    fun obj(text: String?): Map<String, Any?>? {
        val start = text?.indexOf('{')?.takeIf { it >= 0 } ?: return null
        return runCatching { Reader(text, start).value() as? Map<String, Any?> }.getOrNull()
    }

    /** [s] as a JSON string, with its quotation marks. */
    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' || c == '\\' -> append('\\').append(c)
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    private class Reader(private val s: String, private var i: Int) {
        private fun space() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            space()
            return when (s[i]) {
                '{' -> objectValue()
                '[' -> arrayValue()
                '"' -> string()
                else -> {
                    val from = i
                    while (i < s.length && s[i] !in ",]}" && !s[i].isWhitespace()) i++
                    require(i > from)
                    s.substring(from, i).takeIf { it != "null" }
                }
            }
        }

        private fun objectValue(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++
            while (true) {
                space()
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return out }
                val key = string()
                space()
                require(s[i] == ':')
                i++
                out[key] = value()
            }
        }

        private fun arrayValue(): List<Any?> {
            val out = ArrayList<Any?>()
            i++
            while (true) {
                space()
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; return out }
                out += value()
            }
        }

        private fun string(): String {
            require(s[i] == '"')
            i++
            val out = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') {
                    i++
                    when (val c = s[i]) {
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000c')
                        'u' -> { out.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> out.append(c)
                    }
                } else out.append(s[i])
                i++
            }
            i++
            return out.toString()
        }
    }
}

/** The value of the first of [keys] that is present and not empty, as text. */
internal fun Map<String, Any?>.str(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { k -> (this[k] as? String)?.trim()?.takeIf { it.isNotEmpty() } }

/** The list under [key]; only its objects. */
@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.objects(key: String): List<Map<String, Any?>> =
    (this[key] as? List<Any?>).orEmpty().mapNotNull { it as? Map<String, Any?> }

/** Cuts a stream of JSON objects that follow each other without any separator into single objects. */
internal class JsonSplitter {
    private val current = java.io.ByteArrayOutputStream()
    private var depth = 0
    private var inString = false
    private var escaped = false

    fun feed(data: ByteArray, count: Int): List<String> {
        val out = ArrayList<String>()
        for (n in 0 until count) {
            val c = data[n].toInt().toChar()
            if (depth == 0 && c != '{') continue // between two objects
            current.write(data[n].toInt())
            when {
                escaped -> escaped = false
                inString -> if (c == '\\') escaped = true else if (c == '"') inString = false
                c == '"' -> inString = true
                c == '{' -> depth++
                c == '}' -> if (--depth == 0) {
                    out += String(current.toByteArray(), Charsets.UTF_8)
                    current.reset()
                }
            }
        }
        return out
    }
}
