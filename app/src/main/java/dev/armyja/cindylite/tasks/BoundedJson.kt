package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject

/** Android's JSONTokener accepts comments, unquoted keys and trailing input. Require unambiguous JSON. */
internal class BoundedJson(
    private val source: String,
    private val maxDepth: Int,
    private val maxItems: Int,
    private val maxString: Int,
    private val blockedKeys: Set<String> = emptySet()
) {
    private var pos = 0
    private var items = 0

    fun readObject(): JSONObject {
        val result = value(0) as JSONObject
        skip()
        require(pos == source.length)
        return result
    }

    private fun skip() {
        while (pos < source.length && source[pos] in " \r\t\n") pos++
    }

    private fun consume(c: Char): Boolean {
        skip()
        if (source.getOrNull(pos) != c) return false
        pos++
        return true
    }

    private fun value(depth: Int): Any {
        require(depth <= maxDepth && ++items <= maxItems)
        skip()
        return when (source[pos]) {
            '{' -> {
                pos++
                val obj = JSONObject()
                if (!consume('}')) {
                    do {
                        val name = string()
                        require(name !in blockedKeys && !obj.has(name) && consume(':'))
                        obj.put(name, value(depth + 1))
                    } while (consume(','))
                    require(consume('}'))
                }
                obj
            }
            '[' -> {
                pos++
                val array = JSONArray()
                if (!consume(']')) {
                    do { array.put(value(depth + 1)) } while (consume(','))
                    require(consume(']'))
                }
                array
            }
            '"' -> string()
            else -> {
                val first = pos
                while (pos < source.length && source[pos] !in " \r\t\n,]}") pos++
                when (val token = source.substring(first, pos)) {
                    "true" -> true
                    "false" -> false
                    "null" -> JSONObject.NULL
                    else -> {
                        require(token.length <= 80 && decimal.matches(token))
                        token.toIntOrNull() ?: token.toLongOrNull() ?: token.toDouble().also { require(it.isFinite()) }
                    }
                }
            }
        }
    }

    private fun string(): String {
        require(consume('"'))
        val value = StringBuilder()
        while (pos < source.length) {
            val ch = source[pos++]
            require(ch >= ' ')
            if (ch == '"') return value.toString().also { require(it.length <= maxString) }
            if (ch != '\\') value.append(ch)
            else value.append(when (val escaped = source[pos++]) {
                '"', '\\', '/' -> escaped
                'b' -> '\b'
                'f' -> '\u000c'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    var unit = 0
                    repeat(4) {
                        val digit = source[pos++]
                        require(digit.code < 128)
                        unit = unit * 16 + digit.digitToInt(16)
                    }
                    unit.toChar()
                }
                else -> error("escape")
            })
        }
        error("string")
    }

    private companion object {
        val decimal = Regex("""-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?""")
    }
}
