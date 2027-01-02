package dev.armyja.cindylite

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Local unit tests use real app resource IDs and XML, without an Android runtime. */
abstract class LocalizedTest {
    companion object {
        private val ids = R.string::class.java.fields.associate { it.name to it.getInt(null) }
        private val counts = R.plurals::class.java.fields.associate { it.getInt(null) to it.name }

        internal fun resources(directory: String): Map<String, String> = buildMap {
            val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            val folder = File("src/main/res", directory)
            for (file in folder.listFiles().orEmpty().filter { it.extension == "xml" }) {
                val doc = builder.parse(file)
                val strings = doc.getElementsByTagName("string")
                for (index in 0 until strings.length) {
                    val entry = strings.item(index)
                    val name = entry.attributes.getNamedItem("name").nodeValue
                    if (name == "app_name") continue
                    check(name !in this) { "Duplicate string $name in $directory" }
                    put(name, entry.textContent.replace("\\n", "\n").replace("\\'", "'")
                        .replace("\\u0020", " ").replace("\\\"", "\""))
                }
                val plurals = doc.getElementsByTagName("plurals")
                for (index in 0 until plurals.length) {
                    val group = plurals.item(index) as org.w3c.dom.Element
                    val items = group.getElementsByTagName("item")
                    val name = group.getAttribute("name")
                    for (i in 0 until items.length) {
                        val item = items.item(i) as org.w3c.dom.Element
                        val key = name + "@" + item.getAttribute("quantity")
                        check(put(key, item.textContent) == null) { "Duplicate plural $key in $directory" }
                    }
                }
            }
            check(isNotEmpty()) { "No app strings in $directory" }
        }

        internal fun loadLanguage(tag: String, directory: String): Catalogue {
            val locale = Locale.forLanguageTag(tag)
            val all = resources(directory)
            val values = all.filterKeys { '@' !in it }.mapKeys { ids.getValue(it.key) }
            return Catalogue(tag, text = { id, args ->
                val pattern = values.getValue(id)
                if (args.isEmpty()) pattern else String.format(locale, pattern, *args)
            }, quantity = { id, count, args ->
                val form = if (locale.language == "en" && count == 1) "one" else "other"
                String.format(locale, all.getValue(counts.getValue(id) + "@" + form), count, *args)
            })
        }
        internal val chinese by lazy { loadLanguage("zh-CN", "values") }
    }

    init { catalogue = chinese }
}
