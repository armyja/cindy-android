package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnswerCardTest {
    private val first = """{"version":1,"seq":1,"op":"create","kind":"stack","id":"group"}"""
    private val empty = AnswerCard(emptyList(), false)
    private fun parse(lines: String) = parseAnswerCard(lines.trimIndent(), false)
    private fun value(expr: String, state: Map<String, Any> = emptyMap()) = empty.resolve(JSONObject(expr), state)

    @Test fun editsUseCurrentSiblingIndexAndRemovalDropsEntireSubtree() {
        val card = checkNotNull(parse("""
            $first
            {"seq":2,"op":"create","kind":"code","id":"body","parent":"group","props":{"language":"kt","text":"val"}}
            {"seq":3,"op":"append","id":"body","text":" n = 2"}
            {"seq":4,"op":"patch","id":"body","props":{"language":"kotlin"}}
            {"seq":5,"op":"create","kind":"text","id":"lead","parent":"group","index":0}
            {"seq":6,"op":"create","kind":"row","id":"temporary","parent":"group"}
            {"seq":7,"op":"move","id":"lead","parent":"temporary"}
            {"seq":8,"op":"move","id":"body","parent":"root","index":0}
            {"seq":9,"op":"remove","id":"temporary"}
            {"seq":10,"op":"create","kind":"heading","id":"lead","parent":"group","props":"A"}
            {"seq":11,"op":"append","id":"lead","text":"B"}
            {"seq":12,"op":"patch","id":"lead","props":{"text":"C"},"style":{"fontWeight":"bold"}}
            {"seq":13,"op":"append","id":"lead","text":"\u4E2D\n\"D\""}
        """))
        assertFalse(card.incomplete)
        assertEquals(listOf("body", "group"), card.roots.map { it.id })
        val body = card.roots.first().props
        assertEquals("val n = 2", body.getString("text"))
        assertEquals("kotlin", body.getString("language"))
        val title = card.roots.last().children.single()
        assertEquals("C中\n\"D\"", title.props.getString("text"))
        assertEquals("bold", title.props.getJSONObject("style").getString("fontWeight"))
    }

    @Test fun streamingOnlyCommitsCompleteLinesIncludingWindowsLineEndings() {
        val next = """{"seq":2,"op":"create","id":"note","kind":"text","parent":"group"}"""
        assertNull(parseAnswerCard(first, true))
        val partial = checkNotNull(parseAnswerCard(first + "\r\n" + next.dropLast(1), true))
        assertTrue(partial.incomplete)
        assertTrue(partial.roots.single().children.isEmpty())
        val done = checkNotNull(parseAnswerCard(first + "\r\n" + next, false))
        assertFalse(done.incomplete)
        val second = checkNotNull(parseAnswerCard(first + "\n" + next + "\n", true))
        assertEquals("note", done.roots.single().children.single().id)
        assertEquals("note", second.roots.single().children.single().id)
        assertNull(parseAnswerCard(first + "\n" + next.dropLast(1), false))
        assertNull(parseAnswerCard(first + "\n" + next.dropLast(1) + "\n", true))
    }

    @Test fun rejectsAmbiguousOperationsAndNonJsonSyntax() {
        val invalid = listOf(
            first.replace("\"version\":1,", ""),
            first.replace("version\":1", "version\":2"),
            first.replace("seq\":1", "seq\":1.1"),
            first.replace("seq\":1", "seq\":2"),
            first.replace("seq\":1", "seq\":1,\"seq\":1"),
            first.replace("stack", "unsupported"),
            first.replace("group", "bad.name"),
            first.replace("group", "x".repeat(81)),
            first.replace("group", "__proto__"),
            first.replace("\"id\"", "'id'"),
            first.dropLast(1) + ",}",
            first.dropLast(1) + ""","props":{"nested":{"constructor":"bad"}}}""",
            first.dropLast(1) + ""","props":{"value":1e900}}""",
            first.dropLast(1) + ""","props":{"text":"\q"}}""",
            first + " true",
            first + "\n" + first,
            first + "\n" + """{"seq":3,"op":"remove","id":"group"}""",
            first + "\n" + """{"seq":2,"op":"patch","id":"missing","props":{}}""",
            first + "\n" + """{"seq":2,"op":"create","kind":"row","id":"group"}""",
            first + "\n" + """{"seq":2,"op":"create","kind":"row","id":"new","index":2}""",
            first + "\n" + """{"seq":2,"op":"move","id":"group","parent":"root","index":-1}""",
            first + "\n" + """{"seq":2,"op":"run","id":"group"}""",
        )
        invalid.forEachIndexed { i, source -> assertNull("case $i", parse(source)) }
    }

    @Test fun rejectsNonContainersCyclesDepthAndVolume() {
        val nested = (2..32).joinToString("\n", prefix = "$first\n") {
            val parent = if (it == 2) "group" else "n${it - 1}"
            """{"seq":$it,"op":"create","id":"n$it","kind":"row","parent":"$parent"}"""
        }
        assertNotNull(parse(nested))
        assertNull(parse(nested + "\n" + """{"seq":33,"op":"create","id":"child","kind":"text","parent":"n32"}"""))
        assertNull(parse(nested + "\n" + """{"seq":33,"op":"move","id":"group","parent":"n32"}"""))
        assertNull(parse(nested + "\n" + """{"seq":33,"op":"move","id":"n2","parent":"n2"}"""))
        assertNull(parse("""
            $first
            {"seq":2,"op":"create","kind":"stat","id":"leaf"}
            {"seq":3,"op":"move","id":"group","parent":"leaf"}
        """))
        assertNull(parse(first + " ".repeat(131072)))
        assertNull(parse("[".repeat(30000) + "]".repeat(30000)))
        val wide = (2..2049).joinToString("\n", prefix = "$first\n") {
            """{"seq":$it,"op":"create","id":"n$it","kind":"stat"}"""
        }
        assertNotNull(parse(wide.substringBeforeLast('\n')))
        assertNull(parse(wide))
    }

    @Test fun inputsAndComputedValuesResolveForwardAndFollowCurrentEdits() {
        val card = checkNotNull(parse("""
            {"seq":1,"version":1,"op":"create","kind":"heading","id":"summary","props":{"text":{"op":"concat","args":["Total ",{"ref":"total"}]}}}
            {"seq":2,"op":"create","kind":"stat","id":"total","props":{"value":{"op":"mul","args":[{"ref":"price"},{"ref":"n"}]}}}
            {"seq":3,"op":"create","kind":"input","id":"price","props":{"default":"3.50"}}
            {"seq":4,"op":"create","kind":"range","id":"quantity","props":{"bind":"n","min":2}}
            {"seq":5,"op":"create","kind":"check","id":"checked"}
            {"seq":6,"op":"create","kind":"details","id":"more"}
            {"seq":7,"op":"create","kind":"input","id":"name"}
        """))
        val ref = JSONObject("""{"ref":"summary"}""")
        assertEquals(mapOf("price" to "3.50", "n" to 2, "checked" to false, "more" to false, "name" to ""), card.defaults)
        assertEquals("Total 7", card.resolve(ref))
        assertEquals("Total 10.5", card.resolve(ref, mapOf("n" to 3)))
        assertEquals("Total 7", card.resolve(ref))
        assertNull(card.resolve(ref, mapOf("price" to "")))
        assertEquals(320, card.resolve(JSONObject().put("ref", "\$width"), mapOf("\$width" to 320)))
    }

    @Test fun scalarOperationsAreLazyTypedAndFinite() {
        assertEquals("ok", value("""{"op":"if","args":[{"op":"lt","args":[2,4]},"ok",{"ref":"missing"}]}"""))
        assertEquals(false, value("""{"op":"eq","args":[1,"1"]}"""))
        assertEquals(true, value("""{"op":"eq","args":[1,1.0]}"""))
        assertEquals(true, value("""{"op":"gt","args":[7,{"op":"sub","args":[8,2]}]}"""))
        assertEquals(2.33, value("""{"op":"round","args":[{"op":"div","args":[7,3]},2]}"""))
        assertEquals(11.0, value("""{"op":"add","args":[{"op":"min","args":[2,4]},{"op":"max","args":[3,9]}]}"""))
        assertNull(value("""{"op":"add","args":[" ",4]}"""))
        assertNull(value("""{"op":"div","args":[4,0]}"""))
        assertNull(value("""{"op":"mul","args":[1e300,1e300]}"""))
        assertNull(value("""{"op":"sub","args":[1]}"""))
        assertNull(value("""{"op":"concat","args":["a",{"ref":"missing"}]}"""))
        assertNull(value("""{"op":"fetch","args":["https://example.invalid"]}"""))
    }


    @Test fun readsBoundListsWithoutMutatingTheirOrder() {
        val rows = JSONArray("""[
            {"name":"Cindy","amount":10,"type":"a"},
            {"name":"Alice","amount":2,"type":"b"},
            {"name":"Bill","amount":2,"type":"a"}
        ]""")
        val state = mapOf("rows" to rows)
        val sorted = value("""{"op":"sort","args":[{"ref":"rows"},"amount"]}""", state) as JSONArray
        assertEquals("Alice", sorted.getJSONObject(0).getString("name"))
        assertEquals("Bill", sorted.getJSONObject(1).getString("name"))
        assertEquals("Cindy", sorted.getJSONObject(2).getString("name"))
        assertEquals("Cindy", rows.getJSONObject(0).getString("name"))
        assertEquals("Cindy", value("""{"ref":"rows.0.name"}""", state))
        assertEquals(12.0, value("""{"op":"sum","args":[{"op":"filter","args":[{"ref":"rows"},"type","a"]},"amount"]}""", state))
        assertEquals(3, value("""{"op":"len","args":[{"op":"filter","args":[{"ref":"rows"},"type",""]}]}""", state))
        assertEquals(1, value("""{"op":"len","args":[{"op":"search","args":[{"ref":"rows"},"IND","name"]}]}""", state))
        assertEquals(2, value("""{"op":"len","args":[{"op":"search","args":[{"ref":"rows"},"2"]}]}""", state))
        assertEquals("[9,2,1]", value("""{"op":"json","args":[{"op":"sort","args":[[2,1,9],"","desc"]}]}"""))
        assertNull(value("""{"op":"sort","args":[[1,3],"","up"]}"""))
        assertNull(value("""{"op":"filter","args":[{"ref":"rows"},"prototype",0]}""", state))
        assertNull(value("""{"ref":"rows.-1.name"}""", state))
        assertNull(value("""{"ref":"rows.1.__proto__"}""", state))
        assertNull(value("""{"ref":"rows.4.name"}""", state))
    }

    @Test fun cyclicExpressionsAndOversizedExpansionsAreUnavailable() {
        val card = checkNotNull(parse("""
            {"seq":1,"version":1,"op":"create","kind":"text","id":"a","props":{"text":{"ref":"b"}}}
            {"seq":2,"op":"create","kind":"stat","id":"b","props":{"value":{"ref":"a"}}}
        """))
        assertNull(card.resolve(JSONObject().put("ref", "a")))
        val array = JSONArray()
        array.put(array)
        assertNull(value("""{"op":"json","args":[{"ref":"cycle"}]}""", mapOf("cycle" to array)))
        var tree = JSONObject().put("ref", "text")
        repeat(12) {
            tree = JSONObject().put("op", "concat").put("args", JSONArray().put(tree).put(tree))
        }
        assertNull(empty.resolve(tree, mapOf("text" to "a".repeat(8192))))
        val grand = JSONObject().put("op", "concat").put("args", JSONArray(List(33) { "a" }))
        assertNull(empty.resolve(grand))
        assertNull(empty.resolve(JSONArray(List(501) { 1 })))
    }

    @Test fun inlineChildrenAndBoundTablesKeepOnlyPlainDefaults() {
        val card = checkNotNull(parse("""
            {"seq":1,"version":1,"op":"create","kind":"group","id":"header","props":{"children":[{"kind":"text","text":"hello"}]}}
            {"seq":2,"op":"create","kind":"table","id":"table","props":{"bind":"items","default":[{"total":2},{"total":3}]}}
        """))
        assertEquals("hello", card.roots.first().children.single().props.getString("text"))
        assertFalse(card.roots.first().props.has("children"))
        assertEquals(5.0, card.resolve(JSONObject("""{"op":"sum","args":[{"ref":"items"},"total"]}""")))
        val raw = JSONObject("""{"op":"add","args":[1,2]}""")
        assertSame(raw, value("""{"ref":"object"}""", mapOf("object" to raw)))
    }

    @Test fun appendingAndPatchingReuseOnlyUnchangedBranches() {
        val stream = CardStreamParser()
        val original = first + "\n" + """
            {"seq":2,"op":"create","id":"chart","parent":"group","kind":"chart"}
            {"seq":3,"op":"create","id":"t","parent":"group","kind":"text","props":"A"}
        """.trimIndent() + "\n"
        val before = requireNotNull(stream.advance(original, true))
        val more = original + """{"seq":4,"op":"append","id":"t","text":"B"}""" + "\n"
        val after = requireNotNull(stream.advance(more + "{", true))
        fun AnswerCard.child(index: Int) = roots.single().children[index]
        assertSame(before.child(0), after.child(0))
        assertNotSame(before.child(1), after.child(1))
        assertEquals("A", before.child(1).props.getString("text"))
        assertEquals("AB", after.child(1).props.getString("text"))
        val patch = more + """{"seq":5,"op":"patch","id":"t","props":{"text":"C"}}"""
        val last = requireNotNull(stream.advance(patch, false))
        assertEquals("AB", after.child(1).props.getString("text"))
        assertEquals("C", last.child(1).props.getString("text"))
        assertSame(after.child(0), last.child(0))
        assertFalse(last.incomplete)
        assertNull(stream.advance(patch + "bad", false))
        assertEquals("A", requireNotNull(stream.advance(original, true)).child(1).props.getString("text"))
        val correction = original.replace("A", "Z")
        assertEquals("Z", requireNotNull(stream.advance(correction, true)).child(1).props.getString("text"))
    }
}
