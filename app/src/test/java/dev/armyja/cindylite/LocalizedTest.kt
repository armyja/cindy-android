package dev.armyja.cindylite

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Local unit tests use real app resource IDs and XML, without an Android runtime. */
abstract class LocalizedTest {
    companion object {
        private val ids = R.string::class.java.fields.associate { it.name to it.getInt(null) }

        internal fun resources(directory: String): Map<String, String> = buildMap {
            val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            val folder = File("src/main/res", directory)
            for (file in folder.listFiles().orEmpty().filter { it.extension == "xml" }) {
                val strings = builder.parse(file).getElementsByTagName("string")
                for (index in 0 until strings.length) {
                    val entry = strings.item(index)
                    val name = entry.attributes.getNamedItem("name").nodeValue
                    if (name == "app_name") continue
                    check(name !in this) { "Duplicate string $name in $directory" }
                    put(name, entry.textContent.replace("\\n", "\n").replace("\\'", "'")
                        .replace("\\u0020", " ").replace("\\\"", "\""))
                }
            }
            check(isNotEmpty()) { "No app strings in $directory" }
        }

        internal fun loadLanguage(tag: String, directory: String): Catalogue {
            val locale = Locale.forLanguageTag(tag)
            val values = resources(directory).mapKeys { ids.getValue(it.key) }
            return Catalogue(tag) { id, args ->
                val pattern = values.getValue(id)
                if (args.isEmpty()) pattern else String.format(locale, pattern, *args)
            }
        }
        internal val chinese by lazy { loadLanguage("zh-CN", "values") }
    }

    init { catalogue = chinese }
}
