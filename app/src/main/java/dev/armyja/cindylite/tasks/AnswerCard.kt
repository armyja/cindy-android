package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode

internal data class AnswerNode(
    val id: String, val kind: String, val props: JSONObject, val children: List<AnswerNode>,
) {
    override fun toString() = "AnswerNode($kind)"
}

private const val MAX_SOURCE = 128 * 1024
private const val MAX_NODES = 2048
private const val MAX_DEPTH = 32
private const val MAX_TEXT = 65_536
private val nodeName = Regex("[A-Za-z0-9_-]{1,80}")
private val blockedKeys = setOf("__proto__", "prototype", "constructor")
private val containers = setOf("stack", "row", "grid", "group", "form", "details", "tabs", "repeat")
private val textNodes = setOf("heading", "text", "markdown", "math", "code", "diagram")
private val inputs = setOf("input", "range", "select", "check", "details", "tabs", "annotate")
// The parser and the exhaustive Compose renderer share a single vocabulary.
internal enum class AnswerKind(val wire: String) {
    GROUP("group"), STACK("stack"), FORM("form"), ROW("row"),
    GRID("grid"), DIVIDER("divider"), TEXT("text"), HEADING("heading"),
    MARKDOWN("markdown"), MATH("math"), DIAGRAM("diagram"), CODE("code"),
    STAT("stat"), BADGE("badge"), ICON("icon"), REPEAT("repeat"),
    DETAILS("details"), TABS("tabs"), STEPS("steps"), TABLE("table"),
    CHART("chart"), CHECK("check"), SELECT("select"), RANGE("range"),
    INPUT("input"), IMAGE("image"), VIDEO("video"), AUDIO("audio"),
    SVG("svg"), ANNOTATE("annotate"), BUTTON("button");

    companion object {
        private val lookup = entries.associateBy { it.wire }
        fun from(value: String) = lookup[value]
    }
}

private fun safePath(path: String) = path.length in 1..256 && path.split('.').all {
    it.isNotBlank() && it !in blockedKeys
}

private fun scalar(value: Any?) = when (value) {
    is Number -> value.toDouble().isFinite()
    is String -> value.length <= MAX_TEXT
    is Boolean -> true
    else -> false
}

internal class AnswerCard(
    val roots: List<AnswerNode>,
    val incomplete: Boolean,
    internal val source: String? = null
) {
    private val formulas = mutableMapOf<String, Any>()
    val defaults: Map<String, Any> = buildMap {
        fun visit(node: AnswerNode) {
            val props = node.props
            val bind = props.opt("bind") as? String
            if (node.kind in inputs || node.kind == "table" && bind != null) {
                val name = bind ?: node.id
                require(safePath(name))
                val initial = props.opt("default")
                put(name, when {
                    node.kind == "table" || node.kind == "annotate" -> initial as? JSONArray ?: JSONArray()
                    scalar(initial) -> checkNotNull(initial)
                    node.kind == "details" || node.kind == "check" -> false
                    node.kind == "range" -> props.opt("min") as? Number ?: 0
                    else -> ""
                })
            }
            if (node.kind == "stat" || node.kind == "text" || node.kind == "heading") {
                val expression = if (props.isNull("value")) props.opt("text") else props.opt("value")
                if (expression != null) formulas[node.id] = expression
            }
            node.children.forEach(::visit)
        }
        roots.forEach(::visit)
    }

    /** References are data, never a second layer of executable expressions. Memoization is per evaluation. */
    fun resolve(raw: Any?, state: Map<String, Any> = emptyMap()): Any? = when (raw) {
        is JSONObject, is JSONArray -> Formula(state, defaults, formulas).read(raw)
        else -> raw?.takeIf(::scalar)
    }
}

/** Use only committed JSON lines during a stream. A bad transaction falls back to the source. */
internal fun parseAnswerCard(jsonLines: String, streaming: Boolean): AnswerCard? =
    CardStreamParser().advance(jsonLines, streaming)

/** One visible segment owns its parser. A corrected prefix or a failed edit discards the draft. */
internal class CardStreamParser {
    private var prefix = ""
    private var sequence = 0
    private var tree = CardTree()

    @Synchronized
    fun advance(jsonLines: String, streaming: Boolean): AnswerCard? {
        if (jsonLines.length > MAX_SOURCE || jsonLines.toByteArray().size > MAX_SOURCE) return null
        val end = if (streaming) jsonLines.lastIndexOf('\n') + 1 else jsonLines.length
        if (end == 0) return null
        if (end < prefix.length || !jsonLines.startsWith(prefix) ||
            end > prefix.length && prefix.isNotEmpty() && !prefix.endsWith('\n')) reset()
        return try {
            for (line in jsonLines.substring(prefix.length, end).lineSequence()) {
                if (line.isBlank()) continue
                require(line.length <= MAX_TEXT + 1024)
                val operation = CardJson(line).operation()
                require(operation.whole("seq") == ++sequence)
                if (sequence == 1 || operation.has("version")) require(operation.whole("version") == 1)
                tree.apply(operation)
            }
            prefix = jsonLines.substring(0, end)
            if (sequence == 0) null else AnswerCard(tree.roots.map { it.freeze() }, streaming, source = prefix)
        } catch (_: Exception) {
            reset()
            null
        }
    }

    private fun reset() {
        prefix = ""
        sequence = 0
        tree = CardTree()
    }
}

private fun JSONObject.whole(name: String): Int {
    val value = (get(name) as Number).toDouble()
    require(value.toInt().toDouble() == value)
    return value.toInt()
}

private class Draft(val id: String, val kind: String, private var props: JSONObject) {
    private var frozen: AnswerNode? = null

    // Views keep the previous immutable snapshot while a worker parses the next operations.
    private fun prepareEdit() {
        if (frozen != null) {
            props = JSONObject(props, props.keys().asSequence().toList().toTypedArray())
            frozen = null
        }
    }

    var parent: Draft? = null
    val children = mutableListOf<Draft>()
    private var appended: StringBuilder? = null

    fun append(value: String) {
        prepareEdit()
        val text = appended ?: StringBuilder(props.opt("text") as? String ?: "").also { appended = it }
        require(text.length + value.length <= MAX_TEXT)
        text.append(value)
    }

    fun patch(changes: JSONObject) {
        prepareEdit()
        if (changes.has("text")) appended = null
        for (key in changes.keys()) props.put(key, changes.get(key))
    }

    fun height(): Int = 1 + (children.maxOfOrNull { it.height() } ?: 0)

    fun freeze(): AnswerNode {
        val previous = frozen
        if (previous != null && children.isEmpty() && previous.children.isEmpty()) return previous
        val next = children.map { it.freeze() }
        if (previous != null && previous.children.size == next.size &&
            next.indices.all { previous.children[it] === next[it] }) return previous
        if (previous == null) appended?.let { props.put("text", it.toString()) }
        return AnswerNode(id, kind, props, next).also { frozen = it }
    }
}

private class CardTree {
    val roots = mutableListOf<Draft>()
    private val index = mutableMapOf<String, Draft>()

    fun apply(op: JSONObject) {
        val id = op.get("id") as String
        require(nodeName.matches(id) && id !in blockedKeys)
        val current = index[id]
        when (op.get("op")) {
            "create" -> create(id, op, destination(op))
            "append" -> {
                require(current != null && current.kind in textNodes)
                current.append(op.get("text") as String)
            }
            "patch" -> {
                require(current != null && (op.has("props") || op.has("style")))
                val changes = properties(op, current.kind)
                require(!changes.has("children"))
                current.patch(changes)
            }
            "remove" -> {
                require(current != null)
                detach(current)
                remove(current)
            }
            "move" -> {
                require(current != null && op.has("parent"))
                val parent = destination(op)
                detach(current)
                attach(current, parent, op)
            }
            else -> error("op")
        }
    }

    private fun destination(op: JSONObject): Draft? {
        if (!op.has("parent") || op.get("parent") == "root") return null
        return index.getValue(op.get("parent") as String)
    }

    private fun properties(op: JSONObject, kind: String): JSONObject {
        val props = when (val p = op.opt("props")) {
            null -> JSONObject()
            is JSONObject -> p
            is String -> {
                require(kind in textNodes)
                JSONObject().put("text", p)
            }
            else -> error("props")
        }
        if (!props.has("style") && op.has("style")) props.put("style", op.getJSONObject("style"))
        if (props.has("style")) require(props.opt("style") is JSONObject)
        return props
    }

    private fun create(id: String, op: JSONObject, parent: Draft?, inline: Boolean = false) {
        require(index.size < MAX_NODES && id !in index && id !in blockedKeys && nodeName.matches(id))
        val kind = op.get("kind") as String
        require(AnswerKind.from(kind) != null)
        val props = properties(op, kind)
        if (inline && !op.has("props") && op.has("text")) props.put("text", op.get("text") as String)
        val node = Draft(id, kind, props)
        attach(node, parent, op)
        index[id] = node
        val raw = props.remove("children") ?: (if (inline) op.opt("children") else null) ?: return
        require(raw is JSONArray && kind in containers)
        for (i in 0 until raw.length()) {
            val child = raw.getJSONObject(i)
            val suffix = "-${i + 1}"
            val key = if (child.has("id")) child.get("id") as String else id.take(80 - suffix.length) + suffix
            create(key, child, node, true)
        }
    }

    private fun attach(node: Draft, parent: Draft?, op: JSONObject) {
        require(parent == null || parent.kind in containers)
        var depth = node.height()
        var ancestor = parent
        while (ancestor != null) {
            require(ancestor !== node && ++depth <= MAX_DEPTH)
            ancestor = ancestor.parent
        }
        val siblings = parent?.children ?: roots
        val at = if (op.has("index")) op.whole("index") else siblings.size
        require(at in 0..siblings.size)
        siblings.add(at, node)
        node.parent = parent
    }

    private fun detach(node: Draft) {
        (node.parent?.children ?: roots).remove(node)
        node.parent = null
    }

    private fun remove(node: Draft) {
        index.remove(node.id)
        node.children.forEach(::remove)
    }
}

/** Android's JSONTokener accepts comments, unquoted keys and trailing input. Require unambiguous JSON. */
private class CardJson(private val source: String) {
    private var pos = 0
    private var items = 0

    fun operation(): JSONObject {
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
        require(depth <= 40 && ++items <= 16_384)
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
            if (ch == '"') return value.toString().also { require(it.length <= MAX_TEXT) }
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


private class Formula(
    private val state: Map<String, Any>,
    private val defaults: Map<String, Any>,
    private val formulas: Map<String, Any>,
) {
    private val visiting = hashSetOf<String>()
    private val memo = mutableMapOf<String, Any?>()
    private var work = 8192
    private var characters = MAX_SOURCE * 2
    private var frames = 0

    private fun budget(count: Int): Boolean {
        if (count > characters) return false
        characters -= count
        return true
    }

    fun read(raw: Any?, depth: Int = 0): Any? {
        // A chain of computed nodes can cross several separately nested expressions.
        if (--work < 0 || depth > 16 || frames >= 48) return null
        frames++
        return try { evaluate(raw, depth) } finally { frames-- }
    }

    private fun evaluate(raw: Any?, depth: Int): Any? {
        if (scalar(raw)) return raw
        if (raw is JSONArray) return raw.takeIf { data(it) }
        if (raw !is JSONObject) return null
        if (raw.has("ref")) {
            if (raw.has("op") || raw.has("args")) return null
            return reference(raw.opt("ref") as? String ?: return null)
        }
        val operation = raw.opt("op") as? String ?: return null
        val input = raw.optJSONArray("args") ?: return null
        val count = input.length()
        if (count > 32) return null
        if (operation == "if") {
            if (count != 3) return null
            val condition = read(input.opt(0), depth + 1) ?: return null
            val yes = when (condition) {
                is Boolean -> condition
                is Number -> condition.toDouble() != 0.0
                is String -> condition.isNotEmpty()
                else -> true
            }
            return read(input.opt(if (yes) 1 else 2), depth + 1)
        }
        val args = List(count) { read(input.opt(it), depth + 1) ?: return null }
        return calculate(operation, args)
    }

    private fun reference(path: String): Any? {
        if (!safePath(path)) return null
        if (path in state || path in defaults) return (state[path] ?: defaults[path])?.takeIf { data(it) }
        val keys = path.split('.')
        if (keys.size > 9) return null
        val key = keys.first()
        var value: Any = if (key in state || key in defaults) {
            state[key] ?: defaults[key] ?: return null
        } else {
            val expression = formulas[key] ?: return null
            if (key !in memo) {
                if (visiting.size >= MAX_DEPTH || !visiting.add(key)) return null
                memo[key] = read(expression)
                visiting.remove(key)
            }
            memo[key] ?: return null
        }
        for (segment in keys.drop(1)) {
            value = when (value) {
                is JSONObject -> value.opt(segment)
                is JSONArray -> {
                    if (!segment.all { it in '0'..'9' }) return null
                    val index = segment.toIntOrNull()?.takeIf { it in 0..499 } ?: return null
                    value.opt(index)
                }
                else -> null
            } ?: return null
        }
        return value.takeIf { data(it) }
    }

    // State supplied by a renderer can also contain arrays. Bound its size and reject cyclic data.
    private fun data(value: Any?, depth: Int = 0): Boolean {
        if (--work < 0) return false
        if (value is String) return value.length <= MAX_TEXT && budget(value.length)
        if (scalar(value)) return true
        if (depth >= 8) return false
        return when (value) {
            is JSONArray -> value.length() <= 500 &&
                (0 until value.length()).all { data(value.opt(it), depth + 1) }
            is JSONObject -> value.length() <= 500 && value.keys().asSequence().all {
                it !in blockedKeys && budget(it.length) && data(value.opt(it), depth + 1)
            }
            else -> false
        }
    }

    private fun calculate(op: String, args: List<Any>): Any? {
        val first = args.firstOrNull()
        if (op == "filter" || op == "search" || op == "sort") {
            if (first !is JSONArray || first.length() > 500) return null
            return rows(op, first, args.drop(1))
        }
        if (op == "len" && args.size == 1) return when (first) {
            is JSONArray -> first.length()
            is String -> first.length
            else -> null
        }
        if (op == "sum" && first is JSONArray && args.size in 1..2) {
            val key = args.getOrNull(1)
            if (key != null && (key !is String || key in blockedKeys)) return null
            var sum = 0.0
            for (i in 0 until first.length()) {
                val value = if (key is String) first.optJSONObject(i)?.opt(key) else first.opt(i)
                if (value == null || value == "") continue
                sum += number(value) ?: return null
            }
            return sum.takeIf { it.isFinite() }
        }
        if (op == "json" && args.size == 1 && first != null && data(first)) {
            val encoded = when (first) {
                is String -> JSONObject.quote(first)
                is Number -> plain(first)
                else -> first.toString()
            }
            return encoded.takeIf { it.length <= 16_000 && budget(it.length) }
        }
        if (args.any { !scalar(it) }) return null
        if (op == "concat") {
            val result = StringBuilder()
            for (value in args) {
                val part = plain(value)
                if (result.length + part.length > MAX_TEXT || !budget(part.length)) return null
                result.append(part)
            }
            return result.toString()
        }
        if (op == "eq" && args.size == 2) {
            val a = args.first()
            val b = args.last()
            return if (a is Number && b is Number) a.toDouble() == b.toDouble() else a == b
        }
        if (args.isEmpty()) return null
        val numbers = args.map { number(it) ?: return null }
        val x = numbers.first()
        if (op == "round" && args.size <= 2) {
            val digits = numbers.getOrNull(1) ?: 0.0
            if (digits !in 0.0..6.0 || digits % 1.0 != 0.0) return null
            return BigDecimal(x).setScale(digits.toInt(), RoundingMode.HALF_UP).toDouble()
        }
        val result = when (op) {
            "add" -> numbers.sum()
            "mul" -> numbers.reduce { a, b -> a * b }
            "min" -> numbers.min()
            "max" -> numbers.max()
            else -> {
                if (args.size != 2) return null
                val y = numbers.last()
                when (op) {
                    "sub" -> x - y
                    "div" -> x / y
                    "lt" -> return x < y
                    "gt" -> return x > y
                    else -> return null
                }
            }
        }
        return result.takeIf { it.isFinite() }
    }

    private fun rows(op: String, array: JSONArray, args: List<Any>): JSONArray? {
        fun validField(key: Any) = key is String && key.length <= 256 && key !in blockedKeys
        fun field(row: Any, key: String): Any? = if (key.isEmpty()) row else (row as? JSONObject)?.opt(key)
        fun text(value: Any?) = if (value != null && scalar(value)) plain(value) else ""
        val rows = List(array.length()) { array.get(it) }
        val first = args.firstOrNull() ?: return null
        val result = when (op) {
            "filter" -> {
                if (args.size != 2 || !validField(first) || !scalar(args[1])) return null
                val key = first as String
                val wanted = text(args[1])
                if (wanted.isEmpty()) return array
                rows.filter { text(field(it, key)) == wanted }
            }
            "search" -> {
                if (!scalar(first) || args.drop(1).any { !validField(it) }) return null
                val query = text(first).trim()
                if (query.isEmpty()) return array
                if (query.length > 256) return null
                val keys = args.drop(1).distinct().map { it as String }
                fun matches(value: Any?) = text(value).contains(query, ignoreCase = true)
                rows.filter { row ->
                    when {
                        keys.isNotEmpty() -> keys.any { matches(field(row, it)) }
                        row is JSONObject -> row.keys().asSequence().any { matches(row.opt(it)) }
                        else -> matches(row)
                    }
                }
            }
            "sort" -> {
                val order = args.getOrNull(1) ?: "asc"
                if (args.size > 2 || !validField(first) || order != "asc" && order != "desc") return null
                val key = first as String
                // Choose one ordering for the entire column, even with mixed text and numbers.
                val numeric = rows.all { field(it, key) is Number }
                val byField = if (numeric) compareBy<Any> { (field(it, key) as Number).toDouble() }
                    else compareBy<Any> { text(field(it, key)) }
                rows.sortedWith(if (order == "desc") byField.reversed() else byField)
            }
            else -> return null
        }
        return JSONArray().apply { result.forEach { put(it) } }
    }

    private fun number(value: Any): Double? = when (value) {
        is Number -> value.toDouble()
        is Boolean -> if (value) 1.0 else 0.0
        is String -> value.trim().takeIf { it.length in 1..100 }?.toDoubleOrNull()
        else -> null
    }?.takeIf { it.isFinite() }

    private fun plain(value: Any): String {
        if (value !is Number) return value.toString()
        val x = value.toDouble()
        if (x == 0.0) return "0"
        val decimal = BigDecimal.valueOf(x).stripTrailingZeros()
        return if (kotlin.math.abs(x) in 1e-6..<1e21) decimal.toPlainString()
        else decimal.toString().lowercase()
    }
}
